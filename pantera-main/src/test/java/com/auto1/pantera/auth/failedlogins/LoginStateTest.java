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
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LoginState}: what the failed logins of one user name
 * mean under a policy, at a given time.
 */
final class LoginStateTest {

    /**
     * A point in time.
     */
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /**
     * Default policy: delay from the second failure, lock at the third,
     * only an admin unlocks.
     */
    private static final FailedLoginsConfig POLICY = FailedLoginsConfig.defaults();

    /**
     * Policy without a lock.
     */
    private static final FailedLoginsConfig NO_LOCK =
        new FailedLoginsConfig(2, 1, 60, 0, 0, 0, false);

    /**
     * Policy that unlocks by itself after 30 minutes.
     */
    private static final FailedLoginsConfig AUTO_UNLOCK =
        new FailedLoginsConfig(2, 1, 60, 3, 30, 0, false);

    @Test
    void nameWithoutFailuresIsAdmitted() {
        MatcherAssert.assertThat(
            LoginState.NONE.admission(LoginStateTest.NOW, LoginStateTest.POLICY),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void firstFailureBringsNoDelayAndNoLock() {
        final LoginState state =
            LoginState.NONE.failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "one failure is counted", state.failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the next login is admitted at once",
            state.admission(LoginStateTest.NOW, LoginStateTest.POLICY),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void secondFailureDelaysTheNextLoginByFourSeconds() {
        final LoginState state = LoginState.NONE
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY)
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "right after the failure the wait is four seconds",
            state.admission(LoginStateTest.NOW, LoginStateTest.POLICY),
            new IsEqual<>(Admission.delayed(4L))
        );
        MatcherAssert.assertThat(
            "a started second counts as a whole one",
            state.admission(LoginStateTest.NOW.plusMillis(3001L), LoginStateTest.POLICY),
            new IsEqual<>(Admission.delayed(1L))
        );
        MatcherAssert.assertThat(
            "when the delay is over the login is admitted",
            state.admission(LoginStateTest.NOW.plusSeconds(4L), LoginStateTest.POLICY),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void thirdFailureLocksTheName() {
        final LoginState state = LoginStateTest.failures(3, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "the name is locked",
            state.admission(LoginStateTest.NOW, LoginStateTest.POLICY),
            new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "and stays locked, however long ago",
            state.admission(
                LoginStateTest.NOW.plus(Duration.ofDays(3650)), LoginStateTest.POLICY
            ),
            new IsEqual<>(Admission.LOCKED)
        );
    }

    @Test
    void lockKeepsTheTimeItWasSet() {
        final LoginState locked = LoginStateTest.failures(3, LoginStateTest.POLICY);
        final LoginState again =
            locked.failed(LoginStateTest.NOW.plusSeconds(600L), LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            again.lockedAt(), new IsEqual<>(locked.lockedAt())
        );
    }

    @Test
    void withoutLockTheDelayGrowsToItsCap() {
        final LoginState state = LoginStateTest.failures(8, LoginStateTest.NO_LOCK);
        MatcherAssert.assertThat(
            "eight failures do not lock",
            state.locked(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the wait is the longest delay",
            state.admission(LoginStateTest.NOW, LoginStateTest.NO_LOCK),
            new IsEqual<>(Admission.delayed(60L))
        );
    }

    @Test
    void lockEndsByItselfWhenAutomaticUnlockIsOn() {
        final LoginState state = LoginStateTest.failures(3, LoginStateTest.AUTO_UNLOCK);
        MatcherAssert.assertThat(
            "one second before the time the name is locked",
            state.admission(
                LoginStateTest.NOW.plusSeconds(30L * 60L - 1L), LoginStateTest.AUTO_UNLOCK
            ),
            new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "at the time it is admitted",
            state.admission(
                LoginStateTest.NOW.plusSeconds(30L * 60L), LoginStateTest.AUTO_UNLOCK
            ),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void failureAfterAnExpiredLockStartsANewCount() {
        final LoginState state = LoginStateTest.failures(3, LoginStateTest.AUTO_UNLOCK)
            .failed(LoginStateTest.NOW.plusSeconds(3600L), LoginStateTest.AUTO_UNLOCK);
        MatcherAssert.assertThat(
            "the count starts again", state.failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and the name is not locked", state.locked(), new IsEqual<>(false)
        );
    }

    @Test
    void lockSetUnderAnEarlierPolicyHoldsWhenTheLimitIsRaised() {
        final LoginState state = LoginStateTest.failures(3, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            state.admission(
                LoginStateTest.NOW, new FailedLoginsConfig(2, 1, 60, 50, 0, 0, false)
            ),
            new IsEqual<>(Admission.LOCKED)
        );
    }

    @Test
    void delayIsNotEnforcedOnceDelaysAreSwitchedOff() {
        final LoginState state = LoginStateTest.failures(2, LoginStateTest.NO_LOCK);
        MatcherAssert.assertThat(
            state.admission(
                LoginStateTest.NOW, new FailedLoginsConfig(0, 1, 60, 0, 0, 0, false)
            ),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void failuresOlderThanTheForgetTimeDoNotCount() {
        final FailedLoginsConfig forgetful = new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false);
        final LoginState two = LoginStateTest.failures(2, forgetful);
        MatcherAssert.assertThat(
            "one second before the time, a failure is the third and locks",
            two.failed(LoginStateTest.NOW.plusSeconds(30L * 60L - 1L), forgetful).locked(),
            new IsEqual<>(true)
        );
        final LoginState later =
            two.failed(LoginStateTest.NOW.plusSeconds(30L * 60L), forgetful);
        MatcherAssert.assertThat(
            "at the time, a failure is the first of a new count",
            later.failures(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "and locks nobody", later.locked(), new IsEqual<>(false)
        );
    }

    @Test
    void lockIsNotForgottenByTime() {
        final FailedLoginsConfig forgetful = new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false);
        final LoginState locked = LoginStateTest.failures(3, forgetful);
        MatcherAssert.assertThat(
            "the forget time ends no lock",
            locked.admission(LoginStateTest.NOW.plus(Duration.ofDays(30)), forgetful),
            new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "and a failure of a locked name keeps the lock",
            locked.failed(LoginStateTest.NOW.plus(Duration.ofDays(30)), forgetful).locked(),
            new IsEqual<>(true)
        );
    }

    @Test
    void withoutForgetTimeFailuresCountForever() {
        final LoginState two = LoginStateTest.failures(2, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            two.failed(LoginStateTest.NOW.plus(Duration.ofDays(3650)), LoginStateTest.POLICY)
                .locked(),
            new IsEqual<>(true)
        );
    }

    @Test
    void withoutForgetTimeOnlyTheLastDayCountsTowardsTheFullLock() {
        final LoginState one = LoginState.NONE.failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "a failure of a moment ago counts",
            one.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW, LoginStateTest.POLICY
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "so does one of just under a day ago",
            one.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofHours(24)).minusSeconds(1L),
                LoginStateTest.POLICY
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "one of a day ago no longer does, though it still counts for its address",
            one.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofHours(24)),
                LoginStateTest.POLICY
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void withForgetTimeFailuresCountTowardsTheFullLockUntilForgotten() {
        final FailedLoginsConfig forgetful = new FailedLoginsConfig(2, 1, 60, 3, 0, 2880, false);
        final LoginState one = LoginState.NONE.failed(LoginStateTest.NOW, forgetful);
        MatcherAssert.assertThat(
            "the forget time, not the day, decides",
            one.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofHours(47)), forgetful
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a forgotten failure does not count",
            one.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofHours(48)), forgetful
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor does an address without failures",
            LoginState.NONE.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW, forgetful
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void failureBeforeTheLastSuccessDoesNotCountTowardsTheFullLock() {
        final LoginState one = LoginState.NONE.failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        final LoginState user = LoginState.NONE.succeeded(LoginStateTest.NOW.plusSeconds(1L));
        final Instant later = LoginStateTest.NOW.plusSeconds(2L);
        MatcherAssert.assertThat(
            "a failure before the user's last success no longer counts",
            one.countsTowardsFullLock(user, later, LoginStateTest.POLICY),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor with a forget time",
            one.countsTowardsFullLock(
                user, later, new FailedLoginsConfig(2, 1, 60, 3, 0, 1440, false)
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a failure after the success does",
            one.failed(later, LoginStateTest.POLICY)
                .countsTowardsFullLock(user, later, LoginStateTest.POLICY),
            new IsEqual<>(true)
        );
    }

    @Test
    void lockInForceCountsTowardsTheFullLockWhateverCameAfterIt() {
        final LoginState user = LoginState.NONE.succeeded(LoginStateTest.NOW.plusSeconds(1L));
        MatcherAssert.assertThat(
            "a lock in force counts after the user's last success, two days later too",
            LoginStateTest.failures(3, LoginStateTest.POLICY).countsTowardsFullLock(
                user, LoginStateTest.NOW.plus(Duration.ofDays(2L)), LoginStateTest.POLICY
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "an expired lock counts as its failures do: not when they came before the success",
            LoginStateTest.failures(3, LoginStateTest.AUTO_UNLOCK).countsTowardsFullLock(
                user, LoginStateTest.NOW.plus(Duration.ofMinutes(30L)), LoginStateTest.AUTO_UNLOCK
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void rowKeepsItsNamePendingWhileItStillCounts() {
        final LoginState one = LoginState.NONE.failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "a recent failure keeps the name pending",
            one.pending(
                LoginState.NONE, LoginStateTest.NOW.plusSeconds(3600L), LoginStateTest.POLICY
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a day later, without a forget time, it does not",
            one.pending(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofHours(24L)),
                LoginStateTest.POLICY
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor one before the start of the count",
            one.pending(
                LoginState.NONE.succeeded(LoginStateTest.NOW.plusSeconds(1L)),
                LoginStateTest.NOW.plusSeconds(2L), LoginStateTest.POLICY
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor old failures of a lock in force: the lock keeps the name pending by itself",
            LoginStateTest.failures(3, LoginStateTest.POLICY).pending(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofDays(30L)),
                LoginStateTest.POLICY
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void expiredLockStopsCountingOnceTheForgetTimeHasPassed() {
        final FailedLoginsConfig policy = new FailedLoginsConfig(2, 1, 60, 3, 30, 60, false);
        final LoginState locked = LoginStateTest.failures(3, policy);
        MatcherAssert.assertThat(
            "the lock ended after 30 minutes, the failures still count within the forget time",
            locked.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofMinutes(45L)), policy
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "once the forget time has passed they no longer do",
            locked.countsTowardsFullLock(
                LoginState.NONE, LoginStateTest.NOW.plus(Duration.ofMinutes(60L)), policy
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void restartedStateHoldsNothingButTheStartOfTheCount() {
        final LoginState user = LoginStateTest.failures(3, LoginStateTest.POLICY)
            .unconfirmed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "no lock, no count, no pause; the count towards the full lock starts at that time",
            user.restarted(LoginStateTest.NOW.plusSeconds(5L)),
            new IsEqual<>(
                new LoginState(0, null, null, 0, null, LoginStateTest.NOW.plusSeconds(5L))
            )
        );
    }

    @Test
    void successIsKeptAndForgetsWhatTheRowOfTheUserCounted() {
        final LoginState user = LoginState.NONE
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY)
            .unconfirmed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "the time of the success is kept, the failures and second factors are forgotten",
            user.succeeded(LoginStateTest.NOW.plusSeconds(5L)),
            new IsEqual<>(
                new LoginState(0, null, null, 0, null, LoginStateTest.NOW.plusSeconds(5L))
            )
        );
    }

    @Test
    void successLeavesALockedRowOfTheUserAsItWas() {
        final LoginState locked = LoginStateTest.failures(3, LoginStateTest.POLICY)
            .unconfirmed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "a success ends no lock",
            locked.succeeded(LoginStateTest.NOW.plusSeconds(5L)), new IsEqual<>(locked)
        );
    }

    @Test
    void successChangesSomethingOnlyWhenThereIsSomethingToEnd() {
        final LoginState user = LoginState.NONE.succeeded(LoginStateTest.NOW);
        final LoginState before = new LoginState(1, LoginStateTest.NOW.minusSeconds(1L), null);
        final LoginState after = new LoginState(1, LoginStateTest.NOW.plusSeconds(1L), null);
        MatcherAssert.assertThat(
            "a failure after the last success is one to end",
            user.changedBySuccess(after), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "one before it is ended already",
            user.changedBySuccess(before), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "without a recorded success every failure is one to end",
            LoginState.NONE.changedBySuccess(before), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "unconfirmed second factors are forgotten by a success",
            user.unconfirmed(LoginStateTest.NOW, LoginStateTest.POLICY)
                .changedBySuccess(LoginState.NONE),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a locked row of the user is left as it is",
            LoginStateTest.failures(3, LoginStateTest.POLICY).changedBySuccess(after),
            new IsEqual<>(false)
        );
    }

    @Test
    void lockIsNotInForceOnceTheLockIsSwitchedOff() {
        final LoginState locked = LoginStateTest.failures(3, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "with the lock off, a recorded lock stops nobody",
            locked.admission(LoginStateTest.NOW.plusSeconds(600L), LoginStateTest.NO_LOCK),
            new IsEqual<>(Admission.OPEN)
        );
        MatcherAssert.assertThat(
            "and the next failure starts a new count",
            locked.failed(LoginStateTest.NOW.plusSeconds(600L), LoginStateTest.NO_LOCK)
                .failures(),
            new IsEqual<>(1)
        );
    }

    @Test
    void countDoesNotOverflow() {
        final LoginState state = new LoginState(Integer.MAX_VALUE, null, null)
            .failed(LoginStateTest.NOW, LoginStateTest.NO_LOCK);
        MatcherAssert.assertThat(
            state.failures(), new IsEqual<>(Integer.MAX_VALUE)
        );
    }

    /**
     * State after a number of failures at the same moment.
     * @param count Failures
     * @param policy Policy
     * @return State
     */
    private static LoginState failures(final int count, final FailedLoginsConfig policy) {
        LoginState state = LoginState.NONE;
        for (int idx = 0; idx < count; idx += 1) {
            state = state.failed(LoginStateTest.NOW, policy);
        }
        return state;
    }

    @Test
    void unconfirmedSecondFactorsDelayAndLockNothingBelowTheirLimit() {
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults().withSecondFactor(5, 15);
        LoginState state = LoginState.NONE;
        for (int idx = 0; idx < 4; idx += 1) {
            state = state.unconfirmed(LoginStateTest.NOW, policy);
        }
        MatcherAssert.assertThat(
            "four unconfirmed, no failure, no lock, admitted",
            java.util.List.of(
                String.valueOf(state.unconfirmed()), String.valueOf(state.failures()),
                String.valueOf(state.locked()),
                String.valueOf(state.admission(LoginStateTest.NOW, policy))
            ),
            new IsEqual<>(
                java.util.List.of("4", "0", "false", String.valueOf(Admission.OPEN))
            )
        );
    }

    @Test
    void limitOfUnconfirmedSecondFactorsPausesForThePauseTime() {
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults().withSecondFactor(2, 15);
        final LoginState state = LoginState.NONE
            .unconfirmed(LoginStateTest.NOW, policy)
            .unconfirmed(LoginStateTest.NOW.plusSeconds(60L), policy);
        MatcherAssert.assertThat(
            "paused from the last one, for 15 minutes; open once they have passed",
            java.util.List.of(
                state.admission(LoginStateTest.NOW.plusSeconds(60L), policy),
                state.admission(LoginStateTest.NOW.plusSeconds(60L + 15L * 60L - 1L), policy),
                state.admission(LoginStateTest.NOW.plusSeconds(60L + 15L * 60L), policy)
            ),
            new IsEqual<>(
                java.util.List.of(Admission.paused(900L), Admission.paused(1L), Admission.OPEN)
            )
        );
    }

    @Test
    void unconfirmedSecondFactorsCountOnlyWithinThePauseTimeOfEachOther() {
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults().withSecondFactor(2, 15);
        final LoginState state = LoginState.NONE
            .unconfirmed(LoginStateTest.NOW, policy)
            .unconfirmed(LoginStateTest.NOW.plusSeconds(15L * 60L), policy);
        MatcherAssert.assertThat(
            "the second came too late to add to the first",
            java.util.List.of(
                String.valueOf(state.unconfirmed()),
                String.valueOf(state.admission(LoginStateTest.NOW.plusSeconds(15L * 60L), policy))
            ),
            new IsEqual<>(java.util.List.of("1", String.valueOf(Admission.OPEN)))
        );
    }

    @Test
    void pauseIsOffWithALimitOfZero() {
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults().withSecondFactor(0, 15);
        LoginState state = LoginState.NONE;
        for (int idx = 0; idx < 10; idx += 1) {
            state = state.unconfirmed(LoginStateTest.NOW, policy);
        }
        MatcherAssert.assertThat(
            "no end of a pause, admitted",
            java.util.List.of(
                String.valueOf(state.pausedUntil(policy)),
                String.valueOf(state.admission(LoginStateTest.NOW, policy))
            ),
            new IsEqual<>(java.util.List.of("null", String.valueOf(Admission.OPEN)))
        );
    }

    @Test
    void lockComesBeforeThePause() {
        final FailedLoginsConfig policy = FailedLoginsConfig.defaults().withSecondFactor(1, 15);
        LoginState state = LoginState.NONE.unconfirmed(LoginStateTest.NOW, policy);
        for (int idx = 0; idx < 3; idx += 1) {
            state = state.failed(LoginStateTest.NOW, policy);
        }
        MatcherAssert.assertThat(
            state.admission(LoginStateTest.NOW, policy), new IsEqual<>(Admission.LOCKED)
        );
    }

    @Test
    void longerOfDelayAndPauseApplies() {
        // Two wrong passwords delay by 240 s (60 s x 2 squared); one
        // unconfirmed second factor pauses for one or for 15 minutes.
        final FailedLoginsConfig shortPause = new FailedLoginsConfig(
            1, 60, 3600, 0, 0, 0, false, true, 1, 1, true, 3
        );
        final FailedLoginsConfig longPause = shortPause.withSecondFactor(1, 15);
        final LoginState state = LoginState.NONE
            .unconfirmed(LoginStateTest.NOW, shortPause)
            .failed(LoginStateTest.NOW, shortPause)
            .failed(LoginStateTest.NOW, shortPause);
        MatcherAssert.assertThat(
            "the delay when it ends later, the pause when it does",
            java.util.List.of(
                state.admission(LoginStateTest.NOW, shortPause),
                state.admission(LoginStateTest.NOW, longPause)
            ),
            new IsEqual<>(java.util.List.of(Admission.delayed(240L), Admission.paused(900L)))
        );
    }

    @Test
    void failureAfterAnExpiredLockKeepsTheUnconfirmedSecondFactors() {
        final LoginState state = new LoginState(
            3, LoginStateTest.NOW, LoginStateTest.NOW, 2, LoginStateTest.NOW
        ).failed(LoginStateTest.NOW.plusSeconds(31L * 60L), LoginStateTest.AUTO_UNLOCK);
        MatcherAssert.assertThat(
            "a new count of failures, the second factors as they were",
            java.util.List.of(state.failures(), state.unconfirmed()),
            new IsEqual<>(java.util.List.of(1, 2))
        );
    }

    @Test
    void lockOfTheUserRefusesAnAddressUntilItEnds() {
        final LoginState user = new LoginState(0, null, LoginStateTest.NOW);
        MatcherAssert.assertThat(
            "an address without failures is refused while the user is locked",
            LoginState.NONE.admission(
                user, LoginStateTest.NOW.plusSeconds(30L * 60L - 1L), LoginStateTest.AUTO_UNLOCK
            ),
            new IsEqual<>(Admission.LOCKED)
        );
        MatcherAssert.assertThat(
            "and admitted once the lock of the user ends by itself",
            LoginState.NONE.admission(
                user, LoginStateTest.NOW.plusSeconds(30L * 60L), LoginStateTest.AUTO_UNLOCK
            ),
            new IsEqual<>(Admission.OPEN)
        );
    }

    @Test
    void addressKeepsItsOwnDelayAndLockAndTheUsersPause() {
        final LoginState locked = LoginState.NONE
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY)
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY)
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        final LoginState delayed = LoginState.NONE
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY)
            .failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        final FailedLoginsConfig pause = LoginStateTest.POLICY.withSecondFactor(1, 15);
        final LoginState paused = LoginState.NONE.unconfirmed(LoginStateTest.NOW, pause);
        MatcherAssert.assertThat(
            "the lock of the address, its delay, and the pause of the user",
            java.util.List.of(
                locked.admission(LoginState.NONE, LoginStateTest.NOW, LoginStateTest.POLICY),
                delayed.admission(LoginState.NONE, LoginStateTest.NOW, LoginStateTest.POLICY),
                LoginState.NONE.admission(paused, LoginStateTest.NOW, pause)
            ),
            new IsEqual<>(
                java.util.List.of(Admission.LOCKED, Admission.delayed(4L), Admission.paused(900L))
            )
        );
    }

    @Test
    void rowWithFailuresForgottenByTimeHoldsNothing() {
        final FailedLoginsConfig forget = new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false);
        final LoginState state = LoginState.NONE.failed(LoginStateTest.NOW, forget);
        MatcherAssert.assertThat(
            "a failure counts until the forget time has passed, then nothing does",
            java.util.List.of(
                state.purgeable(LoginStateTest.NOW.plusSeconds(30L * 60L - 1L), forget),
                state.purgeable(LoginStateTest.NOW.plusSeconds(30L * 60L), forget),
                LoginState.NONE.purgeable(LoginStateTest.NOW, forget)
            ),
            new IsEqual<>(java.util.List.of(false, true, true))
        );
    }

    @Test
    void failureWithoutAForgetTimeAlwaysCounts() {
        final LoginState state =
            LoginState.NONE.failed(LoginStateTest.NOW, LoginStateTest.POLICY);
        MatcherAssert.assertThat(
            "with forget time 0 a failure is never forgotten by time",
            state.purgeable(
                LoginStateTest.NOW.plus(java.time.Duration.ofDays(3650L)), LoginStateTest.POLICY
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void lockInForceHoldsItsRowWhileAnEndedOneDoesNot() {
        final FailedLoginsConfig permanent = new FailedLoginsConfig(2, 1, 60, 3, 0, 30, false);
        final FailedLoginsConfig automatic = new FailedLoginsConfig(2, 1, 60, 3, 60, 30, false);
        final LoginState locked = new LoginState(3, LoginStateTest.NOW, LoginStateTest.NOW);
        MatcherAssert.assertThat(
            "a permanent lock holds however old, an automatic one until its time has passed,"
                + " and a lock switched off holds nothing",
            java.util.List.of(
                locked.purgeable(
                    LoginStateTest.NOW.plus(java.time.Duration.ofDays(3650L)), permanent
                ),
                locked.purgeable(LoginStateTest.NOW.plusSeconds(60L * 60L - 1L), automatic),
                locked.purgeable(LoginStateTest.NOW.plusSeconds(60L * 60L), automatic),
                locked.purgeable(
                    LoginStateTest.NOW.plusSeconds(30L * 60L),
                    new FailedLoginsConfig(2, 1, 60, 0, 0, 30, false)
                )
            ),
            new IsEqual<>(java.util.List.of(false, false, true, true))
        );
    }

    @Test
    void unconfirmedSecondFactorHoldsItsRowForThePauseTime() {
        final FailedLoginsConfig pause = LoginStateTest.POLICY.withSecondFactor(5, 15);
        final LoginState state = LoginState.NONE.unconfirmed(LoginStateTest.NOW, pause);
        MatcherAssert.assertThat(
            "an unconfirmed second factor counts until the pause time has passed",
            java.util.List.of(
                state.purgeable(LoginStateTest.NOW.plusSeconds(15L * 60L - 1L), pause),
                state.purgeable(LoginStateTest.NOW.plusSeconds(15L * 60L), pause)
            ),
            new IsEqual<>(java.util.List.of(false, true))
        );
    }

    @Test
    void endedLockWithoutAForgetTimeHoldsItsRowWhileItCountsTowardsTheFullLock() {
        // A login at the address removes an ended lock; until then the row
        // counts towards the lock of every address for a day.
        final FailedLoginsConfig automatic = new FailedLoginsConfig(2, 1, 60, 3, 60, 0, false);
        final LoginState locked = new LoginState(3, LoginStateTest.NOW, LoginStateTest.NOW);
        MatcherAssert.assertThat(
            "kept for the day the full lock counts it, then free to go",
            java.util.List.of(
                locked.purgeable(LoginStateTest.NOW.plus(Duration.ofHours(24L)).minusSeconds(1L),
                    automatic),
                locked.purgeable(LoginStateTest.NOW.plus(Duration.ofHours(24L)), automatic),
                new LoginState(3, LoginStateTest.NOW, null)
                    .purgeable(LoginStateTest.NOW.plus(Duration.ofDays(3650L)), automatic)
            ),
            new IsEqual<>(java.util.List.of(false, true, false))
        );
    }
}
