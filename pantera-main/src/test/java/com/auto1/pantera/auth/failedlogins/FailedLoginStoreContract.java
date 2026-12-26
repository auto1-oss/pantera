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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What every {@link FailedLoginStore} does, whether it keeps the counts in
 * memory or in the database. The rules that depend on time are tested with
 * {@link LoginState}; a test here that needs time to pass ages what the
 * store holds with {@link #elapse(Duration)}.
 */
abstract class FailedLoginStoreContract {

    /**
     * Default policy: lock at the third failure.
     */
    private static final FailedLoginsConfig POLICY = FailedLoginsConfig.defaults();

    /**
     * Where the test logins come from.
     */
    private static final LoginOrigin ORIGIN =
        new LoginOrigin("192.0.2.7", "curl/8.7.1", "repository", "password");

    /**
     * An empty store.
     * @return Store under test
     */
    abstract FailedLoginStore store();

    /**
     * Let time pass for the store last handed out: every time it keeps
     * becomes that much older.
     * @param time How much time passes
     */
    abstract void elapse(Duration time);

    @Test
    void failuresOfAnotherDayDoNotAddUpToTheFullLock() {
        final FailedLoginStore store = this.store();
        store.fail(
            "alice", "198.51.100.1", FailedLoginStoreContract.POLICY,
            FailedLoginStoreContract.ORIGIN
        );
        this.elapse(Duration.ofHours(25));
        store.fail(
            "alice", "198.51.100.2", FailedLoginStoreContract.POLICY,
            FailedLoginStoreContract.ORIGIN
        );
        this.elapse(Duration.ofHours(25));
        MatcherAssert.assertThat(
            "one failure a day at three addresses, without a forget time, is no full lock",
            store.fail(
                "alice", "198.51.100.3", FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN
            ).fullLock(),
            new IsEqual<>(false)
        );
        store.fail(
            "alice", "198.51.100.4", FailedLoginStoreContract.POLICY,
            FailedLoginStoreContract.ORIGIN
        );
        MatcherAssert.assertThat(
            "three addresses within a day are",
            store.fail(
                "alice", "198.51.100.5", FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN
            ).fullLock(),
            new IsEqual<>(true)
        );
    }

    @Test
    void successEndsOtherAddressesContributionToFullLock() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofSeconds(1L));
        store.succeeded("alice", "C");
        this.elapse(Duration.ofSeconds(1L));
        MatcherAssert.assertThat(
            "A and B failed before the success, so D is the one address that counts",
            store.fail("alice", "D", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(false)
        );
        store.fail("alice", "E", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "three addresses that failed after the success lock the user everywhere",
            store.fail("alice", "F", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(true)
        );
    }

    @Test
    void successKeepsOtherAddressCounts() {
        final FailedLoginStore store = this.store();
        for (int idx = 0; idx < 2; idx += 1) {
            store.fail(
                "alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN
            );
        }
        this.elapse(Duration.ofSeconds(1L));
        store.succeeded("alice", "B");
        this.elapse(Duration.ofSeconds(1L));
        final LoginState after = store.fail(
            "alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN
        ).state();
        MatcherAssert.assertThat(
            "the success at B kept the two failures of A: the third reaches the limit of 3",
            List.of(String.valueOf(after.failures()), String.valueOf(after.locked())),
            new IsEqual<>(List.of("3", "true"))
        );
    }

    @Test
    void successForgetsItsOwnAddressAndTheUnconfirmedSecondFactors() {
        final FailedLoginStore store = this.store();
        for (int idx = 0; idx < 2; idx += 1) {
            store.fail(
                "alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN
            );
        }
        store.unconfirmed("alice", FailedLoginStoreContract.POLICY);
        final FailedLoginStore.Seen seen = store.succeeded("ALICE", "A");
        MatcherAssert.assertThat(
            "the address that signed in starts again",
            store.read("alice", "A").state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "the unconfirmed second factors of the user are forgotten",
            store.read("alice", FailedLoginStore.USER_WIDE).state().unconfirmed(),
            new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "the time of the success is the store's, kept on the row of the user",
            store.read("alice", FailedLoginStore.USER_WIDE).state().fullLockCountStart(),
            new IsEqual<>(seen.now())
        );
    }

    @Test
    void successKeepsTheLocksAndTheCountsOfOtherAddresses() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        }
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "C", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofSeconds(1L));
        store.succeeded("alice", "D");
        MatcherAssert.assertThat(
            "the locked address keeps its lock and its count",
            List.of(
                String.valueOf(store.read("alice", "A").state().locked()),
                String.valueOf(store.read("alice", "A").state().failures())
            ),
            new IsEqual<>(List.of("true", "3"))
        );
        MatcherAssert.assertThat(
            "the addresses without a lock keep their counts",
            List.of(
                store.read("alice", "B").state().failures(),
                store.read("alice", "C").state().failures()
            ),
            new IsEqual<>(List.of(1, 1))
        );
        MatcherAssert.assertThat(
            "and the user stays locked at every address",
            store.read("alice", "E").fullLock(), new IsEqual<>(true)
        );
    }

    @Test
    void lockedAddressesKeepCountingAfterSuccess() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        for (final String address : List.of("A", "B")) {
            for (int idx = 0; idx < 3; idx += 1) {
                store.fail("alice", address, policy, FailedLoginStoreContract.ORIGIN);
            }
            this.elapse(Duration.ofSeconds(1L));
            store.succeeded("alice", "D");
            this.elapse(Duration.ofSeconds(1L));
        }
        MatcherAssert.assertThat(
            "A and B were locked before the user signed in and still count: C completes the set",
            store.fail("alice", "C", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(true)
        );
    }

    @Test
    void unlockingFullLockDoesNotRecountOldFailures() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        for (final String address : List.of("A", "B", "C")) {
            store.fail("alice", address, policy, FailedLoginStoreContract.ORIGIN);
        }
        this.elapse(Duration.ofSeconds(1L));
        MatcherAssert.assertThat(
            "the unlock hands back the lock of every address",
            store.unlockFullLock("ALICE").locked(), new IsEqual<>(true)
        );
        this.elapse(Duration.ofSeconds(1L));
        MatcherAssert.assertThat(
            "A, B and C failed before the unlock: one more failure at D sets no full lock",
            store.fail("alice", "D", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the addresses keep their counts",
            store.read("alice", "A").state().failures(), new IsEqual<>(1)
        );
        store.fail("alice", "E", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the count started again at the unlock: D, E and F lock the user everywhere",
            store.fail("alice", "F", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(true)
        );
    }

    @Test
    void unlockingFullLockWhileAddressLocksAreInForceLetsTheNextNewAddressLockAgain() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        for (final String address : List.of("A", "B")) {
            for (int idx = 0; idx < 3; idx += 1) {
                store.fail("alice", address, policy, FailedLoginStoreContract.ORIGIN);
            }
        }
        store.fail("alice", "C", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofSeconds(1L));
        store.unlockFullLock("alice");
        this.elapse(Duration.ofSeconds(1L));
        MatcherAssert.assertThat(
            "A and B are still locked and count: one failure at D locks the user everywhere again",
            store.fail("alice", "D", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(true)
        );
    }

    @Test
    void unlockingFullLockOfANameWithoutRowsCreatesNoRow() {
        final FailedLoginStore store = this.store();
        MatcherAssert.assertThat(
            "nothing was locked", store.unlockFullLock("nobody").locked(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and no row is made for the name",
            List.of(
                String.valueOf(store.read("nobody", FailedLoginStore.USER_WIDE).state()),
                String.valueOf(store.entry("nobody").isPresent())
            ),
            new IsEqual<>(List.of(String.valueOf(LoginState.NONE), "false"))
        );
    }

    @Test
    void forgettingTheRowOfTheUserAloneIsRefused() {
        final FailedLoginStore store = this.store();
        store.fail("alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN);
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> store.forget("alice", FailedLoginStore.USER_WIDE),
            "the lock of every address ends with unlockFullLock, which keeps the start of the count"
        );
    }

    @Test
    void entryLeavesOutTheRowOfTheUserWithNothingOnIt() {
        final FailedLoginStore store = this.store();
        store.fail("alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN);
        store.succeeded("alice", "A");
        MatcherAssert.assertThat(
            "a row of the user with no failure and no lock is no entry",
            store.entry("alice").isPresent(), new IsEqual<>(false)
        );
    }

    @Test
    void countedNamesAreThoseWhoseFailuresStillCount() {
        final FailedLoginStore store = this.store();
        store.fail("alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN);
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail(
                "bob", "B", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN
            );
        }
        store.fail("carol", "C", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofSeconds(1L));
        store.succeeded("carol", "D");
        MatcherAssert.assertThat(
            "a recent failure and a lock count; a failure before the user's success does not",
            new java.util.TreeSet<>(store.counted(FailedLoginStoreContract.POLICY)),
            new IsEqual<>(new java.util.TreeSet<>(List.of("alice", "bob")))
        );
        this.elapse(Duration.ofHours(25L));
        MatcherAssert.assertThat(
            "a day later no failure counts: the lock in force is known from the locks",
            store.counted(FailedLoginStoreContract.POLICY), new IsEqual<>(List.of())
        );
    }

    @Test
    void countedNamesFollowTheForgetTimeWhenOneIsSet() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig forgetful = new FailedLoginsConfig(2, 1, 60, 3, 0, 2880, false);
        store.fail("alice", "A", forgetful, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofHours(30L));
        MatcherAssert.assertThat(
            "without a forget time a failure of 30 hours ago no longer counts",
            store.counted(FailedLoginStoreContract.POLICY), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "with one of two days it still does",
            store.counted(forgetful), new IsEqual<>(List.of("alice"))
        );
    }

    @Test
    void nameWithoutFailuresHasNoState() {
        MatcherAssert.assertThat(
            this.store().read("nobody", FailedLoginStore.USER_WIDE).state(),
                new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void failureIsCountedAndKept() {
        final FailedLoginStore store = this.store();
        final LoginState after = store.fail(
            "alice", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN
        ).state();
        MatcherAssert.assertThat(
            "the failure is counted", after.failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and read back as it was written",
            store.read("alice", FailedLoginStore.USER_WIDE).state(), new IsEqual<>(after)
        );
    }

    @Test
    void thirdFailureLocksAndTheNameIsListed() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 3);
        MatcherAssert.assertThat(
            "the name is locked", store.read("alice",
                FailedLoginStore.USER_WIDE).state().locked(), new IsEqual<>(true)
        );
        final List<LockedName> locked = store.locked();
        MatcherAssert.assertThat(
            "it is the one locked name", locked.size(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "listed with its count", locked.get(0).failures(), new IsEqual<>(3)
        );
        MatcherAssert.assertThat(
            "and where the last failure came from",
            locked.get(0).origin(), new IsEqual<>(FailedLoginStoreContract.ORIGIN)
        );
    }

    @Test
    void entryOfANameCarriesItsStateAndOrigin() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 2);
        final LockedName entry = store.entry(" ALICE ").orElseThrow();
        MatcherAssert.assertThat("count", entry.failures(), new IsEqual<>(2));
        MatcherAssert.assertThat("no lock", entry.lockedAt() == null, new IsEqual<>(true));
        MatcherAssert.assertThat(
            "origin", entry.origin(), new IsEqual<>(FailedLoginStoreContract.ORIGIN)
        );
        MatcherAssert.assertThat(
            "an unknown name has no entry",
            store.entry("nobody").isPresent(), new IsEqual<>(false)
        );
    }

    @Test
    void namesWithFailuresAreListedUntilTheyAreForgotten() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 1);
        FailedLoginStoreContract.fail(store, "Bob", 3);
        MatcherAssert.assertThat(
            "a name with a failure, locked or not, is listed in lower case",
            new java.util.TreeSet<>(store.counted(FailedLoginStoreContract.POLICY)),
            new IsEqual<>(new java.util.TreeSet<>(java.util.List.of("alice", "bob")))
        );
        store.forget("alice");
        MatcherAssert.assertThat(
            "and no longer once its failures are forgotten",
            store.counted(FailedLoginStoreContract.POLICY),
            new IsEqual<>(java.util.List.of("bob"))
        );
    }

    @Test
    void nameThatIsNotLockedIsNotListed() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 2);
        MatcherAssert.assertThat(
            store.locked().size(), new IsEqual<>(0)
        );
    }

    @Test
    void forgettingANameRemovesItsFailuresAndItsLock() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 3);
        MatcherAssert.assertThat(
            "the state that was there is handed back",
            store.forget("alice").locked(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "nothing is left", store.read("alice", FailedLoginStore.USER_WIDE).state(),
                new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "and no lock is listed", store.locked().size(), new IsEqual<>(0)
        );
    }

    @Test
    void forgettingAnUnknownNameChangesNothing() {
        MatcherAssert.assertThat(
            this.store().forget("nobody"), new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void lettersCaseAndSurroundingSpacesDoNotMakeAnotherName() {
        final FailedLoginStore store = this.store();
        store.fail(
            "Alice@Example.COM", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
            FailedLoginStoreContract.ORIGIN
        );
        store.fail(
            " alice@example.com ", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
            FailedLoginStoreContract.ORIGIN
        );
        MatcherAssert.assertThat(
            "both spellings are one account at the directory, and one count here",
            store.read("ALICE@example.com", FailedLoginStore.USER_WIDE).state().failures(),
                new IsEqual<>(2)
        );
    }

    @Test
    void unlockingAllRemovesEveryLockAndNamesThem() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 3);
        FailedLoginStoreContract.fail(store, "bob", 3);
        FailedLoginStoreContract.fail(store, "carol", 1);
        final List<String> unlocked = new ArrayList<>(store.unlockAll());
        unlocked.sort(String::compareTo);
        MatcherAssert.assertThat(
            "the locked names are handed back", unlocked, new IsEqual<>(List.of("alice", "bob"))
        );
        MatcherAssert.assertThat(
            "no lock is left", store.locked().size(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "a name that was not locked keeps its count",
            store.read("carol", FailedLoginStore.USER_WIDE).state().failures(), new IsEqual<>(1)
        );
    }

    @Test
    void nameTooLongForAUserIsNotStored() {
        final FailedLoginStore store = this.store();
        final String name = "a".repeat(256);
        MatcherAssert.assertThat(
            "no failure is counted for it",
            store.fail(name, FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN)
                .state(),
            new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "and none is read", store.read(name, FailedLoginStore.USER_WIDE).state(),
                new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void missingNameIsNotStored() {
        final FailedLoginStore store = this.store();
        MatcherAssert.assertThat(
            "no name",
            store.fail(null, FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN)
                .state(),
            new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "an empty name",
            store.fail("  ", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN)
                .state(),
            new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void overlongOriginIsCutNotRefused() {
        final FailedLoginStore store = this.store();
        store.fail(
            "alice", FailedLoginStore.USER_WIDE, new FailedLoginsConfig(2, 1, 60, 1, 0, 0, false),
            new LoginOrigin("192.0.2.7", "x".repeat(5000), "repository", "password")
        );
        MatcherAssert.assertThat(
            store.locked().get(0).origin().userAgent().length(), new IsEqual<>(512)
        );
    }

    @Test
    @Timeout(60)
    void failuresFromManyThreadsAreAllCounted() throws Exception {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig nolock = new FailedLoginsConfig(0, 1, 60, 0, 0, 0, false);
        final int threads = 16;
        final int each = 5;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            final List<Future<?>> done = new ArrayList<>(threads);
            for (int idx = 0; idx < threads; idx += 1) {
                done.add(
                    pool.submit(
                        () -> {
                            start.await();
                            for (int cnt = 0; cnt < each; cnt += 1) {
                                store.fail("alice", FailedLoginStore.USER_WIDE, nolock,
                                    FailedLoginStoreContract.ORIGIN);
                            }
                            return null;
                        }
                    )
                );
            }
            start.countDown();
            for (final Future<?> one : done) {
                one.get(50, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        MatcherAssert.assertThat(
            store.read("alice", FailedLoginStore.USER_WIDE).state().failures(),
                new IsEqual<>(threads * each)
        );
    }

    @Test
    void unconfirmedSecondFactorIsCountedApartFromTheFailures() {
        final FailedLoginStore store = this.store();
        FailedLoginStoreContract.fail(store, "alice", 1);
        store.unconfirmed("alice", FailedLoginStoreContract.POLICY);
        final LoginState state = store.unconfirmed("alice", FailedLoginStoreContract.POLICY)
            .state();
        MatcherAssert.assertThat(
            "two unconfirmed second factors beside one failed login, kept as read",
            java.util.List.of(
                state.failures(), state.unconfirmed(),
                store.read("alice", FailedLoginStore.USER_WIDE).state().unconfirmed(),
                store.read("alice", FailedLoginStore.USER_WIDE).state().failures()
            ),
            new IsEqual<>(java.util.List.of(1, 2, 2, 1))
        );
        MatcherAssert.assertThat(
            "the origin of the last failed login stays",
            store.entry("alice").orElseThrow().origin(),
            new IsEqual<>(FailedLoginStoreContract.ORIGIN)
        );
    }

    @Test
    void failureKeepsTheUnconfirmedSecondFactors() {
        final FailedLoginStore store = this.store();
        store.unconfirmed("alice", FailedLoginStoreContract.POLICY);
        MatcherAssert.assertThat(
            store.fail("alice", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN)
                .state().unconfirmed(),
            new IsEqual<>(1)
        );
    }

    @Test
    void nameWithOnlyUnconfirmedSecondFactorsIsNotCountedAsFailing() {
        final FailedLoginStore store = this.store();
        store.unconfirmed("alice", FailedLoginStoreContract.POLICY);
        MatcherAssert.assertThat(
            "not among the names with failed logins, not locked",
            java.util.List.of(
                store.counted(FailedLoginStoreContract.POLICY).size(), store.locked().size()
            ),
            new IsEqual<>(java.util.List.of(0, 0))
        );
    }

    @Test
    void forgettingANameRemovesItsUnconfirmedSecondFactors() {
        final FailedLoginStore store = this.store();
        store.unconfirmed("alice", FailedLoginStoreContract.POLICY);
        store.forget("alice");
        MatcherAssert.assertThat(
            store.read("alice", FailedLoginStore.USER_WIDE).state(), new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void failuresCountPerAddress() {
        final FailedLoginStore store = this.store();
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail(
                "alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN
            );
        }
        MatcherAssert.assertThat(
            "the address that failed has the count",
            store.read("alice", "A").state().failures(), new IsEqual<>(3)
        );
        MatcherAssert.assertThat(
            "another address of the name starts at zero",
            store.read("alice", "B").state().failures(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "and is not locked", store.read("alice", "B").state().locked(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the address that failed three times is locked",
            store.read("alice", "A").state().locked(), new IsEqual<>(true)
        );
    }

    @Test
    void fullLockAfterNAddresses() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        MatcherAssert.assertThat(
            "two addresses are not enough",
            store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(false)
        );
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the third address locks the user",
            store.fail("alice", "C", policy, FailedLoginStoreContract.ORIGIN).fullLock(),
            new IsEqual<>(true)
        );
        final FailedLoginStore.Seen other = store.read("alice", "D");
        MatcherAssert.assertThat(
            "an address that never failed is locked out", other.fullLock(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "with a count of its own", other.state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "another user is not affected",
            store.read("bob", "D").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the lock of the user is listed once, on the user-wide row",
            store.locked().stream().map(LockedName::address).toList(),
            new IsEqual<>(List.of(FailedLoginStore.USER_WIDE))
        );
    }

    @Test
    void fullLockOffLocksOnlyAddresses() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(false, 3);
        for (final String address : List.of("A", "B", "C", "D")) {
            store.fail("alice", address, policy, FailedLoginStoreContract.ORIGIN);
        }
        MatcherAssert.assertThat(
            "no full lock", store.read("alice", "E").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nothing is locked", store.locked().size(), new IsEqual<>(0)
        );
    }

    @Test
    void forgetNameClearsAllAddresses() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 2);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        store.unconfirmed("alice", policy);
        MatcherAssert.assertThat(
            "the user is fully locked before", store.read("alice", "C").fullLock(),
            new IsEqual<>(true)
        );
        store.forget("alice");
        MatcherAssert.assertThat(
            "address A is gone", store.read("alice", "A").state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "address B is gone", store.read("alice", "B").state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "the user-wide row is gone",
            store.read("alice", FailedLoginStore.USER_WIDE).state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "and so is the full lock", store.read("alice", "C").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nothing is counted or locked",
            List.of(
                store.counted(FailedLoginStoreContract.POLICY).size(), store.locked().size()
            ),
            new IsEqual<>(List.of(0, 0))
        );
    }

    @Test
    void forgetOneAddressKeepsTheOthers() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the state that was there is handed back",
            store.forget("alice", "A").failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "that address starts again",
            store.read("alice", "A").state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "the other address keeps its count",
            store.read("alice", "B").state().failures(), new IsEqual<>(1)
        );
    }

    @Test
    void existingUserWideLockStillLocks() {
        final FailedLoginStore store = this.store();
        store.fail(
            "alice", FailedLoginStore.USER_WIDE, FailedLoginStoreContract.policy(true, 3),
            FailedLoginStoreContract.ORIGIN
        );
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, true, 3
        );
        store.fail("bob", FailedLoginStore.USER_WIDE, lock1, FailedLoginStoreContract.ORIGIN);
        final FailedLoginStore.Seen seen = store.read("bob", "A");
        MatcherAssert.assertThat(
            "a lock recorded for the user holds for any address",
            seen.fullLock(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the address has no count", seen.state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "a user without a lock stays open",
            store.read("alice", "A").fullLock(), new IsEqual<>(false)
        );
    }

    @Test
    void secondFactorStaysUserWide() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        store.unconfirmed("alice", policy);
        store.unconfirmed("alice", policy);
        MatcherAssert.assertThat(
            "both count on the user-wide row",
            store.read("alice", FailedLoginStore.USER_WIDE).state().unconfirmed(),
            new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "no address has one",
            store.read("alice", "A").state().unconfirmed(), new IsEqual<>(0)
        );
    }

    @Test
    void emptyAddressIsOwnBucketAndNotCountedForFullLock() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        store.fail("alice", "", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", null, policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "an empty address does not count towards the full lock",
            store.read("alice", "C").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "null and empty are one bucket that counts like an address",
            store.read("alice", "").state().failures(), new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "and locks like one",
            store.fail("alice", null, policy, FailedLoginStoreContract.ORIGIN).state().locked(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "without a full lock", store.read("alice", "C").fullLock(), new IsEqual<>(false)
        );
    }

    @Test
    void unlockingAllRemovesEveryRowOfALockedName() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 2);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("bob", "A", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the name is handed back once", store.unlockAll(), new IsEqual<>(List.of("alice"))
        );
        MatcherAssert.assertThat(
            "its address rows are gone too",
            store.read("alice", "A").state(), new IsEqual<>(LoginState.NONE)
        );
        MatcherAssert.assertThat(
            "a name that was not locked keeps its count",
            store.read("bob", "A").state().failures(), new IsEqual<>(1)
        );
    }

    @Test
    void lockOfAnAddressIsListedWithTheAddress() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, false, 3
        );
        store.fail("alice", "A", lock1, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the lock names its address",
            store.locked().stream().map(LockedName::address).toList(), new IsEqual<>(List.of("A"))
        );
        MatcherAssert.assertThat(
            "and the user is not locked on other addresses",
            store.read("alice", "B").fullLock(), new IsEqual<>(false)
        );
    }

    @Test
    void fullLockOffWhenLocksOff() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig nolock = new FailedLoginsConfig(
            0, 1, 60, 0, 0, 0, false, true, 5, 15, true, 3
        );
        for (final String address : List.of("A", "B", "C", "D")) {
            store.fail("alice", address, nolock, FailedLoginStoreContract.ORIGIN);
        }
        MatcherAssert.assertThat(
            "with the account lock off nothing is locked, for every address either",
            store.read("alice", "E").fullLock(), new IsEqual<>(false)
        );
    }

    @Test
    void starAddressIsNotUserWide() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, true, 3
        );
        MatcherAssert.assertThat(
            "an address from a request is never the address of the user",
            List.of(FailedLoginStore.addressOf("*"), FailedLoginStore.addressOf(" * ")),
            new IsEqual<>(List.of("", ""))
        );
        store.fail(
            "alice", FailedLoginStore.addressOf("*"), lock1, FailedLoginStoreContract.ORIGIN
        );
        MatcherAssert.assertThat(
            "so such a failure locks that address only",
            store.read("alice", "B").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and is kept apart from the user-wide row",
            List.of(
                store.read("alice", FailedLoginStore.USER_WIDE).state().failures(),
                store.read("alice", "").state().failures()
            ),
            new IsEqual<>(List.of(0, 1))
        );
    }

    @Test
    void forgettingANameHandsBackTheRowsCombined() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig lock2 = new FailedLoginsConfig(
            0, 1, 60, 2, 0, 0, false, true, 5, 15, true, 3
        );
        store.fail("alice", "A", lock2, FailedLoginStoreContract.ORIGIN);
        for (final String address : List.of("B", "B", "C", "C")) {
            store.fail("alice", address, lock2, FailedLoginStoreContract.ORIGIN);
        }
        final Instant earliest = store.locked().get(0).lockedAt();
        final LoginState gone = store.forget("alice");
        MatcherAssert.assertThat(
            "the failures of the addresses are added up", gone.failures(), new IsEqual<>(5)
        );
        MatcherAssert.assertThat(
            "the earliest lock is the one that is handed back",
            gone.lockedAt(), new IsEqual<>(earliest)
        );
    }

    @Test
    void addressLongerThanTheColumnIsCutNotRefused() {
        final FailedLoginStore store = this.store();
        final String address = "x".repeat(100);
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, false, 3
        );
        store.fail("alice", address, lock1, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "it counts under its first 64 characters",
            store.read("alice", address).state().failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and is listed so",
            store.locked().get(0).address(), new IsEqual<>("x".repeat(64))
        );
    }

    @Test
    void unlockUserWideKeepsAddressLocks() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, true, 2
        );
        store.fail("alice", "A", lock1, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", lock1, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the user is locked everywhere", store.read("alice", "C").fullLock(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "unlocking every address hands back the lock of the user",
            store.unlockFullLock("alice").locked(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the full lock is gone",
            store.read("alice", "C").fullLock(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the address rows keep their state",
            List.of(
                store.read("alice", "A").state().locked(),
                store.read("alice", "B").state().locked()
            ),
            new IsEqual<>(List.of(true, true))
        );
        MatcherAssert.assertThat(
            "and are listed as before",
            store.locked().stream().map(LockedName::address).sorted().toList(),
            new IsEqual<>(List.of("A", "B"))
        );
    }

    @Test
    void forgettingANameAfterTheUnlockOfEveryAddressRemovesEveryRow() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig lock1 = new FailedLoginsConfig(
            2, 1, 60, 1, 0, 0, false, true, 5, 15, true, 2
        );
        store.fail("alice", "A", lock1, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", lock1, FailedLoginStoreContract.ORIGIN);
        store.unlockFullLock("alice");
        MatcherAssert.assertThat(
            "the locks of the addresses are handed back",
            store.forget("alice").locked(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and nothing of the name is left",
            List.of(
                store.locked().size(), store.counted(FailedLoginStoreContract.POLICY).size()
            ),
            new IsEqual<>(List.of(0, 0))
        );
    }

    @Test
    void totalOfANameAddsUpItsRows() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.policy(true, 3);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "", policy, FailedLoginStoreContract.ORIGIN);
        store.unconfirmed("alice", policy);
        final LoginState total = store.total("Alice ");
        MatcherAssert.assertThat(
            "failures of every address, second factors of the user",
            List.of(total.failures(), total.unconfirmed()), new IsEqual<>(List.of(3, 1))
        );
        MatcherAssert.assertThat(
            "a name without rows has none",
            store.total("bob"), new IsEqual<>(LoginState.NONE)
        );
    }

    @Test
    void purgeRemovesTheRowsWhoseFailuresAreForgotten() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.forgetful(0);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofMinutes(31L));
        store.fail("bob", "B", policy, FailedLoginStoreContract.ORIGIN);
        MatcherAssert.assertThat(
            "the row of the forgotten failure goes, then the row of its user; a recent one stays",
            List.of(
                store.purge(policy, 1000).rows(), store.total("alice").failures(),
                store.total("bob").failures()
            ),
            new IsEqual<>(List.of(2, 0, 1))
        );
        MatcherAssert.assertThat(
            "nothing is left to remove", store.purge(policy, 1000).rows(), new IsEqual<>(0)
        );
    }

    @Test
    void purgeKeepsEveryFailureWithoutAForgetTime() {
        final FailedLoginStore store = this.store();
        store.fail("alice", "A", FailedLoginStoreContract.POLICY, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofDays(3650L));
        MatcherAssert.assertThat(
            "with forget time 0 a failure is never forgotten, so its row stays",
            List.of(
                store.purge(FailedLoginStoreContract.POLICY, 1000).rows(),
                store.total("alice").failures()
            ),
            new IsEqual<>(List.of(0, 1))
        );
    }

    @Test
    void purgeNeverRemovesAPermanentLock() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.forgetful(0);
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        }
        this.elapse(Duration.ofDays(3650L));
        MatcherAssert.assertThat(
            "a lock only an admin ends stays, however old its failures",
            List.of(
                String.valueOf(store.purge(policy, 1000).rows()),
                store.locked().stream().map(one -> one.name() + " " + one.address()).toList()
                    .toString()
            ),
            new IsEqual<>(List.of("0", "[alice A]"))
        );
    }

    @Test
    void purgeRemovesALockOnlyOnceItHasEnded() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.forgetful(60);
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        }
        this.elapse(Duration.ofMinutes(59L));
        MatcherAssert.assertThat(
            "the lock is in force though the failures are older than the forget time",
            store.purge(policy, 1000).rows(), new IsEqual<>(0)
        );
        this.elapse(Duration.ofMinutes(1L));
        final FailedLoginStore.Purged purged = store.purge(policy, 1000);
        MatcherAssert.assertThat(
            "once the lock has ended by time the row goes, and the row of its user",
            purged.rows(), new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "the ended lock is reported, so that its unlock is recorded",
            purged.ended(),
            new IsEqual<>(List.of(new FailedLoginStore.Purged.Ended("alice", "A")))
        );
    }

    @Test
    void purgeWithoutAForgetTimeRemovesAnEndedLockOnceTheFullLockNoLongerCountsIt() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy =
            new FailedLoginsConfig(2, 1, 60, 3, 60, 0, false, true, 5, 15, true, 3);
        for (int idx = 0; idx < 3; idx += 1) {
            store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        }
        store.fail("bob", "A", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofHours(24L).minusSeconds(1L));
        MatcherAssert.assertThat(
            "within the day the ended lock still counts towards the lock of every address",
            store.purge(policy, 1000).rows(), new IsEqual<>(0)
        );
        this.elapse(Duration.ofSeconds(1L));
        final FailedLoginStore.Purged purged = store.purge(policy, 1000);
        MatcherAssert.assertThat(
            "then it goes with the row of its user; a failure without a lock stays",
            List.of(
                String.valueOf(purged.rows()), purged.ended().toString(),
                String.valueOf(store.total("bob").failures())
            ),
            new IsEqual<>(
                List.of(
                    "2", List.of(new FailedLoginStore.Purged.Ended("alice", "A")).toString(), "1"
                )
            )
        );
    }

    @Test
    void purgeReportsTheEndedLockOfEveryAddress() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy =
            new FailedLoginsConfig(2, 1, 60, 3, 60, 30, false, true, 5, 15, true, 2);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("bob", "A", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofMinutes(60L));
        final FailedLoginStore.Purged purged = store.purge(policy, 1000);
        MatcherAssert.assertThat(
            "the rows of both names go, and only the lock is reported",
            List.of(String.valueOf(purged.rows()), purged.ended().toString()),
            new IsEqual<>(
                List.of(
                    "5",
                    List.of(
                        new FailedLoginStore.Purged.Ended("alice", FailedLoginStore.USER_WIDE)
                    ).toString()
                )
            )
        );
    }

    @Test
    void purgeKeepsTheRowOfTheUserWhileAnotherRowOfTheNameIsLeft() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.forgetful(0);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofMinutes(31L));
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        this.elapse(Duration.ofSeconds(1L));
        store.succeeded("alice", "C");
        MatcherAssert.assertThat(
            "the forgotten address goes; the user keeps the start of its count beside B",
            List.of(
                String.valueOf(store.purge(policy, 1000).rows()),
                String.valueOf(
                    store.read("alice", FailedLoginStore.USER_WIDE).state().fullLockCountStart()
                        != null
                ),
                String.valueOf(store.read("alice", "B").state().failures())
            ),
            new IsEqual<>(List.of("1", "true", "1"))
        );
        this.elapse(Duration.ofMinutes(31L));
        MatcherAssert.assertThat(
            "once B is forgotten too, both rows go",
            store.purge(policy, 1000).rows(), new IsEqual<>(2)
        );
    }

    @Test
    void purgeKeepsTheRowOfTheUserWhileItsLockOrPauseHolds() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy =
            new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false, true, 5, 15, true, 2);
        store.fail("alice", "A", policy, FailedLoginStoreContract.ORIGIN);
        store.fail("alice", "B", policy, FailedLoginStoreContract.ORIGIN);
        // An admin clears both addresses: the lock of every address stays.
        store.forget("alice", "A");
        store.forget("alice", "B");
        store.unconfirmed("bob", policy);
        this.elapse(Duration.ofMinutes(14L));
        MatcherAssert.assertThat(
            "a full lock in force and a running count of second factors keep their rows",
            store.purge(policy, 1000).rows(), new IsEqual<>(0)
        );
        this.elapse(Duration.ofMinutes(1L));
        MatcherAssert.assertThat(
            "the second factors end with the pause time; the full lock stays",
            List.of(
                String.valueOf(store.purge(policy, 1000).rows()),
                store.locked().stream().map(one -> one.name() + " " + one.address()).toList()
                    .toString()
            ),
            new IsEqual<>(List.of("1", "[alice *]"))
        );
    }

    @Test
    void purgeRemovesAtMostTheRowsItIsAllowed() {
        final FailedLoginStore store = this.store();
        final FailedLoginsConfig policy = FailedLoginStoreContract.forgetful(0);
        for (int idx = 0; idx < 5; idx += 1) {
            store.fail("user" + idx, "A", policy, FailedLoginStoreContract.ORIGIN);
        }
        this.elapse(Duration.ofMinutes(31L));
        MatcherAssert.assertThat(
            "three rows of addresses, then the two others with the five rows of the users",
            List.of(
                store.purge(policy, 3).rows(), store.purge(policy, 100).rows(),
                store.purge(policy, 100).rows()
            ),
            new IsEqual<>(List.of(3, 7, 0))
        );
    }

    /**
     * Policy that forgets failures after 30 minutes.
     * @param unlock Minutes after which a lock ends by itself, 0 for never
     * @return Policy
     */
    private static FailedLoginsConfig forgetful(final int unlock) {
        return new FailedLoginsConfig(2, 1, 60, 3, unlock, 30, false, true, 5, 15, true, 3);
    }

    private static FailedLoginsConfig policy(final boolean full, final int addresses) {
        return new FailedLoginsConfig(2, 1, 60, 3, 0, 0, false, true, 5, 15, full, addresses);
    }

    private static void fail(final FailedLoginStore store, final String name, final int times) {
        for (int idx = 0; idx < times; idx += 1) {
            store.fail(name, FailedLoginStore.USER_WIDE, FailedLoginStoreContract.POLICY,
                FailedLoginStoreContract.ORIGIN);
        }
    }
}
