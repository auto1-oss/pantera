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

import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link InMemoryFailedLoginStore}.
 */
final class InMemoryFailedLoginStoreTest extends FailedLoginStoreContract {

    /**
     * Time that has passed for the store of the test.
     */
    private final AtomicReference<Duration> passed = new AtomicReference<>(Duration.ZERO);

    @Override
    FailedLoginStore store() {
        this.passed.set(Duration.ZERO);
        return new InMemoryFailedLoginStore(() -> Instant.now().plus(this.passed.get()));
    }

    @Override
    void elapse(final Duration time) {
        this.passed.updateAndGet(before -> before.plus(time));
    }

    @Test
    void storeTellsItsOwnTime() {
        final AtomicReference<Instant> clock =
            new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final FailedLoginStore store = new InMemoryFailedLoginStore(clock::get);
        store.fail(
            "alice", FailedLoginStore.USER_WIDE, FailedLoginsConfig.defaults(),
            new LoginOrigin("192.0.2.7", "curl", "repository", "password")
        );
        clock.set(Instant.parse("2026-01-01T00:00:10Z"));
        final FailedLoginStore.Seen seen = store.read("alice", FailedLoginStore.USER_WIDE);
        MatcherAssert.assertThat(
            "the failure carries the time it happened",
            seen.state().lastFailure(), new IsEqual<>(Instant.parse("2026-01-01T00:00:00Z"))
        );
        MatcherAssert.assertThat(
            "a read carries the time of the read",
            seen.now(), new IsEqual<>(Instant.parse("2026-01-01T00:00:10Z"))
        );
    }

    @Test
    void failureForgottenByTimeDoesNotCountTowardsTheFullLock() {
        final AtomicReference<Instant> clock =
            new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        final FailedLoginStore store = new InMemoryFailedLoginStore(clock::get);
        final FailedLoginsConfig policy = new FailedLoginsConfig(
            0, 1, 60, 3, 0, 30, false, true, 5, 15, true, 3
        );
        final LoginOrigin origin = new LoginOrigin("192.0.2.7", "curl", "repository", "password");
        store.fail("alice", "A", policy, origin);
        clock.set(Instant.parse("2026-01-01T00:31:00Z"));
        store.fail("alice", "B", policy, origin);
        MatcherAssert.assertThat(
            "the failure of 31 minutes ago is forgotten, two addresses are left",
            store.fail("alice", "C", policy, origin).fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a third address within the forget time completes the set",
            store.fail("alice", "D", policy, origin).fullLock(), new IsEqual<>(true)
        );
    }
}
