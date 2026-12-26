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
package com.auto1.pantera.auth;

import com.auto1.pantera.LogCapture;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The flag cache of the {@code /api/v1/*} filter on one node: no database, no
 * Valkey. The flag is read from a fake table, the clock is moved by hand and
 * a refresh runs on the calling thread.
 *
 * @since 2.2.21
 */
final class CachedMustChangePasswordTest {

    /**
     * Refresh period of the tests.
     */
    private static final Duration REFRESH = Duration.ofSeconds(10L);

    @Test
    void readsTheFlagOnceWhileFresh() {
        final Table table = new Table().set("admin", true);
        final CachedMustChangePassword cache = table.cache();
        cache.flagged("admin");
        cache.flagged("admin");
        MatcherAssert.assertThat(
            "the flag of a fresh entry", cache.flagged("admin"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "is read from the database once", table.reads.get(), new IsEqual<>(1)
        );
    }

    @Test
    void changeOnThisNodeIsSeenAtOnce() {
        final Table table = new Table().set("admin", true);
        final CachedMustChangePassword cache = table.cache();
        MatcherAssert.assertThat("flagged first", cache.flagged("admin"), new IsEqual<>(true));
        table.set("admin", false);
        cache.invalidate("admin");
        MatcherAssert.assertThat(
            "the password change on this node is seen by the next request",
            cache.flagged("admin"), new IsEqual<>(false)
        );
    }

    @Test
    void flagSetInTheDatabaseIsSeenAfterTheRefresh() {
        final Table table = new Table().set("carol", false);
        final CachedMustChangePassword cache = table.cache();
        MatcherAssert.assertThat("not flagged first", cache.flagged("carol"), new IsEqual<>(false));
        table.set("carol", true);
        MatcherAssert.assertThat(
            "within the refresh period the cached flag is used",
            cache.flagged("carol"), new IsEqual<>(false)
        );
        table.clock.addAndGet(CachedMustChangePasswordTest.REFRESH.plusSeconds(1L).toNanos());
        cache.flagged("carol");
        MatcherAssert.assertThat(
            "after it the flag is read again",
            cache.flagged("carol"), new IsEqual<>(true)
        );
    }

    @Test
    void flagThatWasReadStaysWhenTheDatabaseFails() {
        final Table table = new Table().set("admin", true);
        final CachedMustChangePassword cache = table.cache();
        cache.flagged("admin");
        table.broken = true;
        table.clock.addAndGet(CachedMustChangePasswordTest.REFRESH.plusSeconds(1L).toNanos());
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.auth")) {
            cache.flagged("admin");
            MatcherAssert.assertThat(
                "a flagged user stays flagged while the flag cannot be read again",
                cache.flagged("admin"), new IsEqual<>(true)
            );
            final List<Map<String, Object>> checks = logs.action("password_change_check");
            MatcherAssert.assertThat(
                "the failed refresh is a warning",
                checks.isEmpty() ? "" : String.valueOf(checks.get(0).get("log.level")),
                new IsEqual<>("WARN")
            );
            MatcherAssert.assertThat(
                "naming the user",
                checks.isEmpty() ? "" : checks.get(0).get("user.name"),
                new IsEqual<>("admin")
            );
        }
    }

    @Test
    void failedFirstReadIsNotCached() {
        final Table table = new Table().set("admin", true);
        table.broken = true;
        final CachedMustChangePassword cache = table.cache();
        MatcherAssert.assertThat(
            "a flag that cannot be read is an error of the caller",
            Assertions.assertThrows(IllegalStateException.class, () -> cache.flagged("admin")),
            new IsInstanceOf(IllegalStateException.class)
        );
        table.broken = false;
        MatcherAssert.assertThat(
            "and is read again by the next request",
            cache.flagged("admin"), new IsEqual<>(true)
        );
    }

    @Test
    void entryLivesTenMinutesAfterTheLastRequest() {
        final Table table = new Table().set("admin", true);
        final CachedMustChangePassword cache = table.cache();
        cache.flagged("admin");
        table.clock.addAndGet(Duration.ofSeconds(5L).toNanos());
        cache.flagged("admin");
        table.broken = true;
        table.clock.addAndGet(Duration.ofMinutes(10L).minusSeconds(1L).toNanos());
        MatcherAssert.assertThat(
            "a request 10 minutes after the entry was written, but less after the last"
                + " request, finds the entry: the refresh that fails keeps the flag",
            cache.flagged("admin"), new IsEqual<>(true)
        );
    }

    @Test
    void entryNoRequestAskedForTenMinutesIsDropped() {
        final Table table = new Table().set("admin", true);
        final CachedMustChangePassword cache = table.cache();
        cache.flagged("admin");
        table.clock.addAndGet(Duration.ofSeconds(5L).toNanos());
        cache.flagged("admin");
        table.broken = true;
        table.clock.addAndGet(Duration.ofMinutes(10L).plusSeconds(1L).toNanos());
        MatcherAssert.assertThat(
            "after 10 minutes without a request the entry is gone, and the read that"
                + " follows reaches the database",
            Assertions.assertThrows(IllegalStateException.class, () -> cache.flagged("admin")),
            new IsInstanceOf(IllegalStateException.class)
        );
    }

    @Test
    void userWithoutRowIsNotFlagged() {
        MatcherAssert.assertThat(
            new Table().cache().flagged("env-admin"), new IsEqual<>(false)
        );
    }

    /**
     * The {@code users} table, faked.
     * @since 2.2.21
     */
    private static final class Table {

        /**
         * Flag per user.
         */
        private final Map<String, Boolean> flags = new ConcurrentHashMap<>();

        /**
         * Reads of the flag.
         */
        private final AtomicInteger reads = new AtomicInteger();

        /**
         * Clock of the cache, in nanoseconds.
         */
        private final AtomicLong clock = new AtomicLong();

        /**
         * Whether reading fails.
         */
        private volatile boolean broken;

        /**
         * Set a flag.
         * @param user User
         * @param flag Flag
         * @return This
         */
        Table set(final String user, final boolean flag) {
            this.flags.put(user, flag);
            return this;
        }

        /**
         * The cache on this table, without Valkey.
         * @return Cache
         */
        CachedMustChangePassword cache() {
            return new CachedMustChangePassword(
                user -> {
                    this.reads.incrementAndGet();
                    if (this.broken) {
                        throw new IllegalStateException("connection refused");
                    }
                    return this.flags.getOrDefault(user, false);
                },
                null, CachedMustChangePasswordTest.REFRESH, Runnable::run, this.clock::get
            );
        }
    }
}
