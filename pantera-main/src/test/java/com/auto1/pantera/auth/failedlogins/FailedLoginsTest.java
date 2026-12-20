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

import com.auto1.pantera.LogCapture;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link FailedLogins}: who is locked and where, as every node
 * sees it.
 */
final class FailedLoginsTest {

    /**
     * Address the failures of a test come from.
     */
    private static final String HOME = "192.0.2.7";

    /**
     * Another client address.
     */
    private static final String OTHER = "198.51.100.9";

    /**
     * Clock of the store.
     */
    private AtomicReference<Instant> clock;

    /**
     * Policy in force.
     */
    private AtomicReference<FailedLoginsConfig> policy;

    /**
     * Store shared by the nodes.
     */
    private FailedLoginStore store;

    @BeforeEach
    void setUp() {
        this.clock = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        this.policy = new AtomicReference<>(new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false));
        this.store = new InMemoryFailedLoginStore(this.clock::get);
    }

    @Test
    void nodeThatLocksKnowsItAtOnce() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        MatcherAssert.assertThat(
            node.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(true)
        );
    }

    @Test
    void anotherNodeLearnsOfALockWhenItLoadsTheLockedNames() {
        final FailedLogins first = this.node();
        final FailedLogins second = this.node();
        FailedLoginsTest.lock(first, "alice");
        MatcherAssert.assertThat(
            "before it loads, the other node does not know",
            second.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(false)
        );
        second.refresh();
        MatcherAssert.assertThat(
            "after it loads, it does",
            second.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(true)
        );
    }

    @Test
    void lockIsInForceAfterARestart() {
        FailedLoginsTest.lock(this.node(), "alice");
        final FailedLogins restarted = this.node();
        restarted.refresh();
        MatcherAssert.assertThat(
            restarted.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(true)
        );
    }

    @Test
    void anotherNodeLearnsOfAnUnlockWhenItLoads() {
        final FailedLogins first = this.node();
        final FailedLogins second = this.node();
        FailedLoginsTest.lock(first, "alice");
        second.refresh();
        first.unlock("alice", "admin");
        second.refresh();
        MatcherAssert.assertThat(
            second.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(false)
        );
    }

    @Test
    void lockRemovedFromTheStoreByHandIsPickedUp() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        this.store.forget("alice");
        node.refresh();
        MatcherAssert.assertThat(
            "a lock an operator removed in the database ends at the next load",
            node.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(false)
        );
    }

    @Test
    void expiredLockIsNotInForceAndNotListed() {
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 3, 30, 0, false));
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        this.clock.set(this.clock.get().plusSeconds(30L * 60L));
        node.refresh();
        MatcherAssert.assertThat(
            "the lock is not in force",
            node.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and not listed", node.lockedNames().size(), new IsEqual<>(0)
        );
    }

    @Test
    void switchingTheLockOffUnlocksEveryoneAtTheNextLoad() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        FailedLoginsTest.lock(node, "bob");
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 0, 0, 0, false));
        node.refresh();
        MatcherAssert.assertThat(
            "nobody is locked",
            List.of(
                node.locked("alice", FailedLoginsTest.HOME),
                node.passwordLocked("bob", FailedLoginsTest.HOME)
            ),
            new IsEqual<>(List.of(false, false))
        );
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false));
        node.refresh();
        MatcherAssert.assertThat(
            "and switching the lock on again brings no old lock back",
            node.lockedNames().size(), new IsEqual<>(0)
        );
    }

    @Test
    void detailsOfANameTellItsStateAndWhereTheLastFailureCameFrom() {
        final FailedLogins node = this.node();
        node.failed(
            "alice", new LoginOrigin(FailedLoginsTest.HOME, "curl/8", "repository", "password")
        );
        final LockedName details = node.details("Alice").orElseThrow();
        MatcherAssert.assertThat("count", details.failures(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "not locked", details.lockedAt() == null, new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "origin", details.origin().clientIp(), new IsEqual<>(FailedLoginsTest.HOME)
        );
        MatcherAssert.assertThat(
            "a name without failures has no details",
            node.details("bob").isPresent(), new IsEqual<>(false)
        );
    }

    @Test
    void unlockAllUnlocksEveryNameAndTellsWhich() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        FailedLoginsTest.lock(node, "bob");
        MatcherAssert.assertThat(
            "both names are handed back",
            node.unlockAll("admin").size(), new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "and neither is locked",
            List.of(
                node.locked("alice", FailedLoginsTest.HOME),
                node.locked("bob", FailedLoginsTest.HOME)
            ),
            new IsEqual<>(List.of(false, false))
        );
    }

    @Test
    void unlockOfANameThatIsNotLockedClearsItsCount() {
        final FailedLogins node = this.node();
        node.failed("alice", LoginOrigin.UNKNOWN);
        MatcherAssert.assertThat(
            "no lock was removed", node.unlock("alice", "admin"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the count is gone", node.state("alice").failures(), new IsEqual<>(0)
        );
    }

    @Test
    void lockLimitedToPasswordsLeavesOtherCredentialsAlone() {
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false, false));
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        MatcherAssert.assertThat(
            "the user's password sign-in is locked",
            node.passwordLocked("alice", FailedLoginsTest.HOME), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "keys, sessions and the provider button are not",
            node.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(false)
        );
    }

    @Test
    void lockOfEveryCredentialIsTheDefault() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        MatcherAssert.assertThat(
            List.of(
                node.passwordLocked("alice", FailedLoginsTest.HOME),
                node.locked("alice", FailedLoginsTest.HOME)
            ),
            new IsEqual<>(List.of(true, true))
        );
    }

    @Test
    void uncountableNameIsNeverLocked() {
        final FailedLogins node = this.node();
        MatcherAssert.assertThat(
            List.of(
                node.locked(null, FailedLoginsTest.HOME), node.locked("", FailedLoginsTest.HOME),
                node.locked("a".repeat(300), FailedLoginsTest.HOME), node.fullyLocked(null)
            ),
            new IsEqual<>(List.of(false, false, false, false))
        );
    }

    @Test
    void nameWithAFailureIsPendingUntilALoginSucceeds() {
        final FailedLogins node = this.node();
        MatcherAssert.assertThat(
            "nothing is pending for a name without failures",
            node.pending("alice"), new IsEqual<>(false)
        );
        node.failed("Alice", LoginOrigin.UNKNOWN);
        MatcherAssert.assertThat(
            "one failure makes the next login one to check, not to remember",
            node.pending("alice"), new IsEqual<>(true)
        );
        node.succeeded("alice", "");
        MatcherAssert.assertThat(
            "a success ends it", node.pending("alice"), new IsEqual<>(false)
        );
    }

    @Test
    void strayFailureStopsMakingTheNamePendingOnceOutsideTheWindow() {
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin(FailedLoginsTest.OTHER));
        node.refresh();
        MatcherAssert.assertThat(
            "while the failure counts, the next login of the name is checked",
            node.pending("alice"), new IsEqual<>(true)
        );
        this.clock.set(this.clock.get().plus(java.time.Duration.ofHours(25L)));
        node.refresh();
        MatcherAssert.assertThat(
            "a day later, at an address the user never came back to, it no longer is",
            node.pending("alice"), new IsEqual<>(false)
        );
    }

    @Test
    void lockedNameIsPending() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        MatcherAssert.assertThat(node.pending("alice"), new IsEqual<>(true));
    }

    @Test
    void failureCountedOnAnotherNodeIsPendingHereAfterALoad() {
        final FailedLogins first = this.node();
        final FailedLogins second = this.node();
        first.failed("alice", LoginOrigin.UNKNOWN);
        second.refresh();
        MatcherAssert.assertThat(
            "the other node knows of the failure",
            second.pending("alice"), new IsEqual<>(true)
        );
        first.succeeded("alice", null);
        second.refresh();
        MatcherAssert.assertThat(
            "and of its end", second.pending("alice"), new IsEqual<>(false)
        );
    }

    @Test
    void unlockEndsWhatIsPending() {
        final FailedLogins node = this.node();
        node.failed("alice", LoginOrigin.UNKNOWN);
        node.unlock("alice", "admin");
        MatcherAssert.assertThat(node.pending("alice"), new IsEqual<>(false));
    }

    @Test
    void lockedAtOneAddressOpenAtAnother() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        MatcherAssert.assertThat(
            "the address the guesses came from is locked",
            node.admission("alice", FailedLoginsTest.HOME), new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "another address signs in",
            node.admission("alice", FailedLoginsTest.OTHER), new IsEqual<>(Admission.OPEN)
        );
        MatcherAssert.assertThat(
            "and keeps every credential",
            List.of(
                node.locked("alice", FailedLoginsTest.OTHER), node.fullyLocked("alice"),
                node.locked("alice", FailedLoginsTest.HOME)
            ),
            new IsEqual<>(List.of(false, false, true))
        );
    }

    @Test
    void successAtOneAddressKeepsTheCountOfAnother() {
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin(FailedLoginsTest.OTHER));
        node.failed("alice", FailedLoginsTest.origin(FailedLoginsTest.HOME));
        this.tick();
        node.succeeded("alice", FailedLoginsTest.HOME);
        MatcherAssert.assertThat(
            "the address that signed in starts again, the other keeps its failure",
            List.of(
                this.store.read("alice", FailedLoginsTest.HOME).state().failures(),
                this.store.read("alice", FailedLoginsTest.OTHER).state().failures()
            ),
            new IsEqual<>(List.of(0, 1))
        );
        MatcherAssert.assertThat(
            "so the name is still one to check", node.pending("alice"), new IsEqual<>(true)
        );
    }

    @Test
    void successKeepsTheLockOfAnotherAddress() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        node.failed("alice", FailedLoginsTest.origin(FailedLoginsTest.OTHER));
        this.tick();
        node.succeeded("alice", "203.0.113.50");
        MatcherAssert.assertThat(
            "the address without a lock keeps its count",
            this.store.read("alice", FailedLoginsTest.OTHER).state().failures(),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the locked address stays locked",
            List.of(
                node.admission("alice", FailedLoginsTest.HOME),
                node.admission("alice", FailedLoginsTest.OTHER)
            ),
            new IsEqual<>(List.of(Admission.LOCKED, Admission.OPEN))
        );
        MatcherAssert.assertThat(
            "and the name is still one to check", node.pending("alice"), new IsEqual<>(true)
        );
    }

    @Test
    void typosBetweenSuccessesDoNotAddUpToTheFullLock() {
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin("203.0.113.1"));
        this.tick();
        node.succeeded("alice", "203.0.113.2");
        this.tick();
        node.failed("alice", FailedLoginsTest.origin("203.0.113.3"));
        this.tick();
        node.succeeded("alice", "203.0.113.4");
        this.tick();
        node.failed("alice", FailedLoginsTest.origin("203.0.113.5"));
        MatcherAssert.assertThat(
            "one wrong password at each of three addresses, with sign-ins between, locks nobody",
            List.of(node.fullyLocked("alice"), node.locked("alice", "203.0.113.9")),
            new IsEqual<>(List.of(false, false))
        );
        MatcherAssert.assertThat(
            "though each address keeps its failure",
            node.state("alice").failures(), new IsEqual<>(3)
        );
    }

    @Test
    void guesserIsDelayedAndLockedWhileTheUserSignsInElsewhere() {
        // Delay from the second failure (4 s after it), lock at the third.
        this.policy.set(new FailedLoginsConfig(2, 1, 60, 3, 0, 0, false));
        final FailedLogins node = this.node();
        final String guesser = "203.0.113.66";
        final List<Admission.Kind> seen = new java.util.ArrayList<>(6);
        for (int round = 0; round < 6; round += 1) {
            // A guess every three seconds, when it is let through ...
            final Admission admission = node.admission("alice", guesser);
            seen.add(admission.kind());
            if (admission.kind() == Admission.Kind.OPEN) {
                node.failed("alice", FailedLoginsTest.origin(guesser));
            }
            this.clock.set(this.clock.get().plusSeconds(2L));
            // ... and between the guesses the user's build signs in.
            node.succeeded("alice", FailedLoginsTest.HOME);
            this.tick();
        }
        MatcherAssert.assertThat(
            "the guesser is delayed after its second guess and locked at its third",
            seen,
            new IsEqual<>(
                List.of(
                    Admission.Kind.OPEN, Admission.Kind.OPEN, Admission.Kind.DELAYED,
                    Admission.Kind.OPEN, Admission.Kind.LOCKED, Admission.Kind.LOCKED
                )
            )
        );
        MatcherAssert.assertThat(
            "while the user signs in from its own address",
            List.of(
                String.valueOf(node.admission("alice", FailedLoginsTest.HOME)),
                String.valueOf(node.fullyLocked("alice"))
            ),
            new IsEqual<>(List.of(String.valueOf(Admission.OPEN), "false"))
        );
    }

    @Test
    void lockedAddressesKeepCountingAfterSuccess() {
        final FailedLogins node = this.node();
        for (final String guesser : List.of("203.0.113.1", "203.0.113.2")) {
            for (int idx = 0; idx < 3; idx += 1) {
                node.failed("alice", FailedLoginsTest.origin(guesser));
            }
            this.tick();
            node.succeeded("alice", FailedLoginsTest.HOME);
            this.tick();
        }
        node.failed("alice", FailedLoginsTest.origin("203.0.113.3"));
        MatcherAssert.assertThat(
            "a guesser locked at two addresses who fails at a third locks the user everywhere,"
                + " though the user signed in between",
            List.of(node.fullyLocked("alice"), node.locked("alice", FailedLoginsTest.HOME)),
            new IsEqual<>(List.of(true, true))
        );
    }

    @Test
    void unlockingFullLockDoesNotRecountOldFailures() {
        final FailedLogins node = this.node();
        FailedLoginsTest.fullLock(node, "alice");
        this.tick();
        MatcherAssert.assertThat(
            "the administrator removes the lock of every address",
            node.unlock("alice", FailedLoginStore.USER_WIDE, "admin"), new IsEqual<>(true)
        );
        this.tick();
        node.failed("alice", FailedLoginsTest.origin("203.0.113.4"));
        MatcherAssert.assertThat(
            "the failures before the unlock do not count again: one more sets no full lock",
            List.of(
                String.valueOf(node.fullyLocked("alice")),
                String.valueOf(node.admission("alice", "203.0.113.9"))
            ),
            new IsEqual<>(List.of("false", String.valueOf(Admission.OPEN)))
        );
    }

    @Test
    void successWithNoFailureSinceTheLastOneChangesNothing() {
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin(FailedLoginsTest.OTHER));
        this.tick();
        node.succeeded("alice", FailedLoginsTest.HOME);
        final Instant first = this.clock.get();
        this.tick();
        node.succeeded("alice", FailedLoginsTest.HOME);
        MatcherAssert.assertThat(
            "the first success is recorded, the second has nothing to end and writes nothing",
            this.store.read("alice", FailedLoginStore.USER_WIDE).state().fullLockCountStart(),
            new IsEqual<>(first)
        );
    }

    @Test
    void failuresOfAnotherDayDoNotAddUpToTheFullLock() {
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin("203.0.113.1"));
        this.clock.set(this.clock.get().plus(java.time.Duration.ofHours(25)));
        node.failed("alice", FailedLoginsTest.origin("203.0.113.2"));
        this.clock.set(this.clock.get().plus(java.time.Duration.ofHours(25)));
        node.failed("alice", FailedLoginsTest.origin("203.0.113.3"));
        MatcherAssert.assertThat(
            "without a forget time, only failures of the last day add up to the full lock",
            List.of(
                String.valueOf(node.fullyLocked("alice")),
                String.valueOf(node.admission("alice", "203.0.113.9"))
            ),
            new IsEqual<>(List.of("false", String.valueOf(Admission.OPEN)))
        );
    }

    @Test
    void fullLockBlocksEveryAddress() {
        final FailedLogins node = this.node();
        FailedLoginsTest.fullLock(node, "alice");
        MatcherAssert.assertThat(
            "an address that never failed is locked",
            node.admission("alice", "203.0.113.200"), new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "so is a request without an address",
            node.admission("alice", null), new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "and every credential, wherever it comes from",
            List.of(
                node.fullyLocked("alice"), node.locked("alice", "203.0.113.200"),
                node.locked("alice", null)
            ),
            new IsEqual<>(List.of(true, true, true))
        );
        MatcherAssert.assertThat(
            "the full lock is listed as the lock of every address",
            node.lockedNames().stream().map(LockedName::address).toList(),
            new IsEqual<>(List.of(FailedLoginStore.USER_WIDE))
        );
    }

    @Test
    void fullLockIsKnownToAnotherNodeAfterALoad() {
        final FailedLogins first = this.node();
        final FailedLogins second = this.node();
        FailedLoginsTest.fullLock(first, "alice");
        second.refresh();
        MatcherAssert.assertThat(
            List.of(second.fullyLocked("alice"), second.locked("alice", "203.0.113.200")),
            new IsEqual<>(List.of(true, true))
        );
    }

    @Test
    void unlockOneAddressKeepsFullLock() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        FailedLoginsTest.fullLock(node, "alice");
        MatcherAssert.assertThat(
            "the lock of the address was removed",
            node.unlock("alice", FailedLoginsTest.HOME, "admin"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the address is still refused: the user is locked everywhere",
            node.admission("alice", FailedLoginsTest.HOME), new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "and the full lock stays",
            List.of(node.fullyLocked("alice"), node.locked("alice", FailedLoginsTest.HOME)),
            new IsEqual<>(List.of(true, true))
        );
    }

    @Test
    void unlockOfTheFullLockKeepsTheLockOfAnAddress() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        FailedLoginsTest.fullLock(node, "alice");
        node.unlock("alice", FailedLoginStore.USER_WIDE, "admin");
        MatcherAssert.assertThat(
            "the user is open again where it did not guess",
            node.admission("alice", FailedLoginsTest.OTHER), new IsEqual<>(Admission.OPEN)
        );
        MatcherAssert.assertThat(
            "and still locked where it guessed",
            List.of(node.fullyLocked("alice"), node.locked("alice", FailedLoginsTest.HOME)),
            new IsEqual<>(List.of(false, true))
        );
    }

    @Test
    void unlockNameClearsEverything() {
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        FailedLoginsTest.fullLock(node, "alice");
        MatcherAssert.assertThat(
            "a lock was removed", node.unlock("alice", null, "admin"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "every address signs in",
            List.of(
                node.admission("alice", FailedLoginsTest.HOME),
                node.admission("alice", "203.0.113.1")
            ),
            new IsEqual<>(List.of(Admission.OPEN, Admission.OPEN))
        );
        MatcherAssert.assertThat(
            "nothing is locked, counted or listed",
            List.of(
                String.valueOf(node.fullyLocked("alice")), String.valueOf(node.pending("alice")),
                String.valueOf(node.state("alice").failures()),
                String.valueOf(node.lockedNames().size())
            ),
            new IsEqual<>(List.of("false", "false", "0", "0"))
        );
    }

    @Test
    void starFromAClientCountsInTheBucketOfUnknownAddresses() {
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 1, 0, 0, false));
        final FailedLogins node = this.node();
        node.failed("alice", FailedLoginsTest.origin("*"));
        MatcherAssert.assertThat(
            "the failure is counted where an unknown address is",
            this.store.read("alice", "").state().failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the row of the user is left alone",
            List.of(
                String.valueOf(
                    this.store.read("alice", FailedLoginStore.USER_WIDE).state().failures()
                ),
                String.valueOf(this.store.read("alice", FailedLoginStore.USER_WIDE).fullLock()),
                String.valueOf(node.fullyLocked("alice"))
            ),
            new IsEqual<>(List.of("0", "false", "false"))
        );
        MatcherAssert.assertThat(
            "so the user is locked there only",
            List.of(node.locked("alice", " * "), node.locked("alice", FailedLoginsTest.OTHER)),
            new IsEqual<>(List.of(true, false))
        );
    }

    @Test
    void fullLockPastTheUnlockTimeAdmitsAgainAndIsForgotten() {
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 3, 30, 0, false));
        final FailedLogins node = this.node();
        FailedLoginsTest.fullLock(node, "alice");
        this.clock.set(this.clock.get().plusSeconds(30L * 60L - 1L));
        MatcherAssert.assertThat(
            "one second before the time the user is locked everywhere",
            node.admission("alice", FailedLoginsTest.OTHER), new IsEqual<>(Admission.LOCKED)
        );
        this.clock.set(this.clock.get().plusSeconds(1L));
        MatcherAssert.assertThat(
            "at the time the user signs in again",
            node.admission("alice", FailedLoginsTest.OTHER), new IsEqual<>(Admission.OPEN)
        );
        MatcherAssert.assertThat(
            "and the lock is gone with its count: the user starts again everywhere",
            List.of(
                String.valueOf(this.store.read("alice", FailedLoginsTest.OTHER).fullLock()),
                String.valueOf(node.state("alice").failures()),
                String.valueOf(node.fullyLocked("alice")),
                String.valueOf(node.lockedNames().size())
            ),
            new IsEqual<>(List.of("false", "0", "false", "0"))
        );
    }

    @Test
    void expiredLockOfAnAddressKeepsTheSecondFactorPause() {
        this.policy.set(new FailedLoginsConfig(0, 1, 60, 3, 30, 0, false));
        final FailedLogins node = this.node();
        FailedLoginsTest.lock(node, "alice");
        this.clock.set(this.clock.get().plusSeconds(25L * 60L));
        final com.auto1.pantera.http.auth.LoginSource phone =
            new com.auto1.pantera.http.auth.LoginSource(
                FailedLoginsTest.OTHER, "Mozilla/5.0", "ui"
            );
        for (int idx = 0; idx < FailedLoginsConfig.DEFAULT_SECOND_FACTOR_LIMIT; idx += 1) {
            node.secondFactorFailed("alice", phone);
        }
        this.clock.set(this.clock.get().plusSeconds(5L * 60L));
        MatcherAssert.assertThat(
            "the lock of the address has ended, the pause of the user has not",
            node.admission("alice", FailedLoginsTest.HOME).kind(),
            new IsEqual<>(Admission.Kind.PAUSED)
        );
    }

    @Test
    void failedPasswordLoginsRefusalsAndUnlocksGoToTheReport() {
        final com.auto1.pantera.auth.signin.SignInFailures report =
            new com.auto1.pantera.auth.signin.SignInFailures(
                new com.auto1.pantera.auth.signin.InMemorySignInFailureStore(),
                com.auto1.pantera.settings.policy.SignInReportConfig::defaults
            );
        final FailedLogins node = this.node();
        node.reportTo(report);
        final LoginOrigin maven =
            new LoginOrigin(FailedLoginsTest.HOME, "Apache-Maven/3.9.9", "repository", "password");
        node.failed("Alice", maven);
        node.failed("alice", maven);
        node.failed(
            "alice", new LoginOrigin(FailedLoginsTest.HOME, "IntelliJ", "repository", "api_key")
        );
        // The refusal is noted where the login is checked: there the
        // thread knows where the login came from.
        new com.auto1.pantera.http.auth.PasswordCheck(
            (name, pass) -> {
                node.refuse(Admission.LOCKED, name);
                return java.util.Optional.empty();
            },
            new com.auto1.pantera.http.auth.LoginSource(
                FailedLoginsTest.HOME, "Apache-Maven/3.9.9", "repository"
            )
        ).now("alice", "any");
        node.unlock("alice", FailedLoginsTest.HOME, "admin");
        final com.auto1.pantera.auth.signin.SignInFailure line = report.list(
            new com.auto1.pantera.auth.signin.SignInFailureStore.Query(
                com.auto1.pantera.auth.signin.SignInFailure.PASSWORD, "alice", true, "", 10, 0
            )
        ).items().get(0);
        MatcherAssert.assertThat(
            "the two failed password logins are counted, the rejected key is not one",
            line.hits(), new IsEqual<>(2L)
        );
        MatcherAssert.assertThat(
            "the login refused during the lock is counted apart",
            line.refused(), new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "with the address the failures came from",
            line.clientIp(), new IsEqual<>(FailedLoginsTest.HOME)
        );
        final com.auto1.pantera.auth.signin.SignInFailure unlock = report.list(
            new com.auto1.pantera.auth.signin.SignInFailureStore.Query(
                com.auto1.pantera.auth.signin.SignInFailure.UNLOCK, "alice", true, "", 10, 0
            )
        ).items().get(0);
        MatcherAssert.assertThat(
            "and the unlock names the administrator and the address it unlocked",
            List.of(unlock.actor(), unlock.clientIp()),
            new IsEqual<>(List.of("admin", FailedLoginsTest.HOME))
        );
    }

    @Test
    void loadRemovesOldRowsAtMostEveryFiveMinutes() {
        this.policy.set(new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false));
        this.node().failed("alice", FailedLoginsTest.origin(FailedLoginsTest.HOME));
        this.clock.set(this.clock.get().plus(Duration.ofMinutes(31L)));
        final FailedLogins node = this.node();
        final List<Boolean> kept = new ArrayList<>(3);
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.auth")) {
            // The first load of a node removes nothing: it starts the clock.
            node.refresh();
            kept.add(this.store.entry("alice").isPresent());
            this.clock.set(this.clock.get().plus(Duration.ofMinutes(4L)));
            node.refresh();
            kept.add(this.store.entry("alice").isPresent());
            this.clock.set(this.clock.get().plus(Duration.ofMinutes(1L)));
            node.refresh();
            kept.add(this.store.entry("alice").isPresent());
            MatcherAssert.assertThat(
                "the forgotten failure stays until five minutes after the first load",
                kept, new IsEqual<>(List.of(true, true, false))
            );
            MatcherAssert.assertThat(
                "the run that removed rows says how many",
                logs.action("failed_logins_purge").stream()
                    .map(
                        event -> event.get("log.level") + " "
                            + String.valueOf(event.get("message")).split(":")[0]
                    )
                    .toList(),
                new IsEqual<>(List.of("INFO 2 rows of failed logins removed"))
            );
        }
    }

    @Test
    void purgeRecordsTheUnlockOfALockThatEndedByTime() {
        this.policy.set(new FailedLoginsConfig(2, 1, 60, 3, 60, 30, false));
        final FailedLogins node = this.node();
        node.refresh();
        FailedLoginsTest.lock(node, "alice");
        this.clock.set(this.clock.get().plus(Duration.ofMinutes(65L)));
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.auth")) {
            node.refresh();
            MatcherAssert.assertThat(
                "the lock that the purge removes is logged as ended by time",
                logs.action("account_unlock").stream()
                    .map(event -> event.get("user.name") + ": " + event.get("message"))
                    .toList(),
                new IsEqual<>(
                    List.of(
                        "alice: User unlocked automatically at address " + FailedLoginsTest.HOME
                            + ", 60 minutes after the lock"
                    )
                )
            );
        }
        MatcherAssert.assertThat(
            "and its rows are gone", this.store.entry("alice").isPresent(), new IsEqual<>(false)
        );
    }

    @Test
    void purgeThatFailsIsLoggedAndTheLocksAreLoaded() {
        FailedLoginsTest.lock(this.node(), "alice");
        final FailedLoginStore memory = this.store;
        this.store = (FailedLoginStore) Proxy.newProxyInstance(
            FailedLoginStore.class.getClassLoader(), new Class<?>[] {FailedLoginStore.class},
            (proxy, method, args) -> {
                if ("purge".equals(method.getName())) {
                    throw new IllegalStateException("the database is gone");
                }
                try {
                    return method.invoke(memory, args);
                } catch (final InvocationTargetException err) {
                    throw err.getCause();
                }
            }
        );
        final FailedLogins node = this.node();
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.auth")) {
            node.refresh();
            this.clock.set(this.clock.get().plus(Duration.ofMinutes(5L)));
            node.refresh();
            MatcherAssert.assertThat(
                "the failed run is a warning",
                logs.action("failed_logins_purge").stream()
                    .map(event -> event.get("log.level") + " " + event.get("event.outcome"))
                    .toList(),
                new IsEqual<>(List.of("WARN failure"))
            );
        }
        MatcherAssert.assertThat(
            "and the locks are loaded all the same",
            node.locked("alice", FailedLoginsTest.HOME), new IsEqual<>(true)
        );
    }

    private FailedLogins node() {
        return new FailedLogins(this.store, this.policy::get);
    }

    /**
     * Let a second pass on the clock of the store.
     */
    private void tick() {
        this.clock.set(this.clock.get().plusSeconds(1L));
    }

    /**
     * Lock a name at {@link #HOME}: three failures from there.
     *
     * @param node Node that counts them
     * @param name User name
     */
    private static void lock(final FailedLogins node, final String name) {
        for (int idx = 0; idx < 3; idx += 1) {
            node.failed(name, FailedLoginsTest.origin(FailedLoginsTest.HOME));
        }
    }

    /**
     * Lock a name at every address: one failure from each of three
     * addresses, the number the default policy locks everywhere at.
     *
     * @param node Node that counts them
     * @param name User name
     */
    private static void fullLock(final FailedLogins node, final String name) {
        for (final String address : List.of("203.0.113.1", "203.0.113.2", "203.0.113.3")) {
            node.failed(name, FailedLoginsTest.origin(address));
        }
    }

    private static LoginOrigin origin(final String address) {
        return new LoginOrigin(address, "curl/8", "repository", "password");
    }
}
