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

/**
 * Failed logins counted for one user name, and what they mean under a
 * policy at a given time. The rules of the login delay and the account
 * lock live here and nowhere else: every store keeps this state and asks
 * it.
 *
 * <ul>
 *   <li>A delay is not stored: it is the time of the last failure plus the
 *   delay the policy gives for the count, so a changed policy applies at
 *   once.</li>
 *   <li>A lock is stored with its time and holds whatever the policy says
 *   later about the limit. It ends when an admin removes it, when the
 *   lock is switched off, or, with automatic unlock on, when its time has
 *   passed. A failure after such an end starts a new count.</li>
 *   <li>With a forget time set, a failure that comes that long after the
 *   last one starts a new count as well.</li>
 *   <li>Second factors that were not confirmed are counted apart and never
 *   delay or lock. They count while each comes within the pause time of
 *   the previous one; from the limit on, password sign-in is paused until
 *   the pause time has passed since the last one. Like the delay, the
 *   pause is not stored.</li>
 *   <li>Failures are counted per client address, and a lock of an address
 *   holds there only. The state of the user as a whole carries the lock for
 *   every address and the second factors:
 *   {@link #admission(LoginState, Instant, FailedLoginsConfig)} puts the
 *   two together. The lock for every address ends like any other.</li>
 *   <li>An address whose lock is in force counts towards the lock for
 *   every address. Another address counts while its failures are recent:
 *   its last failure came after the start of that count (the last
 *   successful password login of the user, or the last time an
 *   administrator ended the lock for every address), is not forgotten by
 *   time, and without a forget time is less than {@link #FULL_LOCK_WINDOW}
 *   old ({@link #countsTowardsFullLock(LoginState, Instant, FailedLoginsConfig)}).
 *   Starting the count again ends that part of the failures before it, not
 *   their count: the delay and the lock of each address go on
 *   ({@link #succeeded(Instant)}, {@link #restarted(Instant)}).</li>
 * </ul>
 *
 * @param failures Failed logins counted
 * @param lastFailure Time of the last one, null when there is none
 * @param lockedAt Time the user was locked, null when not locked
 * @param unconfirmed Second factors not confirmed, counted
 * @param lastUnconfirmed Time of the last one, null when there is none
 * @param fullLockCountStart Start of the count towards the lock of every
 *  address: the time of the last successful password login of the user, or
 *  of the last time an administrator ended that lock. Kept on the state of
 *  the user as a whole; null when the count was not started again
 * @since 2.2.15
 */
public record LoginState(
    int failures, Instant lastFailure, Instant lockedAt,
    int unconfirmed, Instant lastUnconfirmed, Instant fullLockCountStart
) {

    /**
     * State of a name without failed logins.
     */
    public static final LoginState NONE = new LoginState(0, null, null, 0, null);

    /**
     * How long the failures of an address count towards the lock of every
     * address when no forget time is set.
     */
    public static final Duration FULL_LOCK_WINDOW = Duration.ofHours(24);

    /**
     * State without a recorded success.
     *
     * @param failures Failed logins counted
     * @param lastFailure Time of the last one, null when there is none
     * @param lockedAt Time the user was locked, null when not locked
     * @param unconfirmed Second factors not confirmed, counted
     * @param lastUnconfirmed Time of the last one, null when there is none
     */
    public LoginState(
        final int failures, final Instant lastFailure, final Instant lockedAt,
        final int unconfirmed, final Instant lastUnconfirmed
    ) {
        this(failures, lastFailure, lockedAt, unconfirmed, lastUnconfirmed, null);
    }

    /**
     * State without unconfirmed second factors.
     *
     * @param failures Failed logins counted
     * @param lastFailure Time of the last one, null when there is none
     * @param lockedAt Time the user was locked, null when not locked
     */
    public LoginState(final int failures, final Instant lastFailure, final Instant lockedAt) {
        this(failures, lastFailure, lockedAt, 0, null);
    }

    /**
     * Whether a lock is recorded. It may have expired: see
     * {@link #admission(Instant, FailedLoginsConfig)}.
     *
     * @return True when the user was locked and nobody unlocked it
     */
    public boolean locked() {
        return this.lockedAt != null;
    }

    /**
     * Whether a login for this name may be checked now.
     *
     * @param now Current time
     * @param policy Policy
     * @return Admission
     */
    public Admission admission(final Instant now, final FailedLoginsConfig policy) {
        final Admission res;
        if (this.locked()) {
            if (this.lockExpired(now, policy)) {
                res = Admission.OPEN;
            } else {
                res = Admission.LOCKED;
            }
        } else {
            res = this.waiting(now, policy);
        }
        return res;
    }

    /**
     * Whether a login from a client address may be checked now, this being
     * the state of that address and {@code user} the state of the user as a
     * whole: its lock for every address and its unconfirmed second factors.
     * While the lock of the user is in force, every address is refused as
     * locked; otherwise the failures and the lock of the address apply, with
     * the pause of the user.
     *
     * @param user State of the user as a whole
     * @param now Current time
     * @param policy Policy
     * @return Admission
     */
    public Admission admission(
        final LoginState user, final Instant now, final FailedLoginsConfig policy
    ) {
        final Admission res;
        if (user.locked() && !user.lockExpired(now, policy)) {
            res = Admission.LOCKED;
        } else {
            res = new LoginState(
                this.failures, this.lastFailure, this.lockedAt,
                user.unconfirmed, user.lastUnconfirmed
            ).admission(now, policy);
        }
        return res;
    }

    /**
     * The state after one more sign-in whose password was accepted but
     * whose second factor was not confirmed. The failed logins, their delay
     * and the lock stay as they are.
     *
     * @param now Time of the sign-in
     * @param policy Policy
     * @return New state
     */
    public LoginState unconfirmed(final Instant now, final FailedLoginsConfig policy) {
        final int count;
        if (this.lastUnconfirmed == null || !now.isBefore(
            this.lastUnconfirmed.plus(Duration.ofMinutes(policy.secondFactorPauseMinutes()))
        )) {
            count = 1;
        } else if (this.unconfirmed == Integer.MAX_VALUE) {
            count = this.unconfirmed;
        } else {
            count = this.unconfirmed + 1;
        }
        return new LoginState(
            this.failures, this.lastFailure, this.lockedAt, count, now, this.fullLockCountStart
        );
    }

    /**
     * When the pause after unconfirmed second factors ends.
     *
     * @param policy Policy
     * @return The end, null when the count has not reached the limit or the
     *  pause is off. It may lie in the past
     */
    public Instant pausedUntil(final FailedLoginsConfig policy) {
        final Instant res;
        if (this.lastUnconfirmed != null && policy.pauses(this.unconfirmed)) {
            res = this.lastUnconfirmed.plus(Duration.ofMinutes(policy.secondFactorPauseMinutes()));
        } else {
            res = null;
        }
        return res;
    }

    /**
     * The state after one more failed login.
     *
     * @param now Time of the failure
     * @param policy Policy
     * @return New state
     */
    public LoginState failed(final Instant now, final FailedLoginsConfig policy) {
        final LoginState res;
        if (this.lockExpired(now, policy) || this.forgotten(now, policy)) {
            res = new LoginState(
                0, null, null, this.unconfirmed, this.lastUnconfirmed, this.fullLockCountStart
            ).failed(now, policy);
        } else {
            final int count;
            if (this.failures == Integer.MAX_VALUE) {
                count = this.failures;
            } else {
                count = this.failures + 1;
            }
            Instant lock = this.lockedAt;
            if (lock == null && policy.locks(count)) {
                lock = now;
            }
            res = new LoginState(
                count, now, lock, this.unconfirmed, this.lastUnconfirmed, this.fullLockCountStart
            );
        }
        return res;
    }

    /**
     * The state of the user as a whole, this state, after a successful
     * password login: the state {@link #restarted(Instant)} at the time of
     * the success, so that no failure before it at an address that is not
     * locked counts towards the lock of every address any more. A success
     * ends no lock: a state with a recorded lock stays as it is.
     *
     * <p>The failures of the addresses are not part of it: only the
     * address the success came from starts again, so the user's own
     * successes never reset the count of a guesser at another address.</p>
     *
     * @param now Time of the success
     * @return New state
     */
    public LoginState succeeded(final Instant now) {
        final LoginState res;
        if (this.locked()) {
            res = this;
        } else {
            res = this.restarted(now);
        }
        return res;
    }

    /**
     * The state of the user as a whole with the count towards the lock of
     * every address started again at a time: no lock, no failures, no
     * unconfirmed second factors, and {@code now} as the start of the
     * count, before which no failure of an address that is not locked
     * counts ({@link #countsTowardsFullLock(LoginState, Instant, FailedLoginsConfig)}).
     * What an administrator's unlock of every address leaves, so that it
     * does not bring old failures back into the count.
     *
     * @param now Time the count starts again
     * @return New state
     */
    public LoginState restarted(final Instant now) {
        return new LoginState(0, null, null, 0, null, now);
    }

    /**
     * Whether a successful password login has something to change in the
     * state of the user as a whole, this state: unconfirmed second factors
     * or failures to forget, or a failure on record after the start of the
     * count towards the lock of every address, whose part in that count the
     * success ends. When it has not, starting the count again changes
     * nothing.
     *
     * @param rows Every row of the user combined
     *  (see {@link FailedLoginStore#combined(java.util.Collection)})
     * @return True when {@link #succeeded(Instant)} would change something
     *  that counts
     */
    public boolean changedBySuccess(final LoginState rows) {
        return !this.locked() && (
            this.failures > 0 || this.unconfirmed > 0 || rows.failedAfter(this.fullLockCountStart)
        );
    }

    /**
     * Whether the counted failures are too old to count.
     *
     * @param now Current time
     * @param policy Policy
     * @return True when a forget time is set, it has passed since the last
     *  failure, and the user is not locked: time ends no lock
     */
    public boolean forgotten(final Instant now, final FailedLoginsConfig policy) {
        return !this.locked() && policy.forgetAfterMinutes() > 0 && this.lastFailure != null
            && !now.isBefore(
                this.lastFailure.plus(Duration.ofMinutes(policy.forgetAfterMinutes()))
            );
    }

    /**
     * Whether nothing in this row counts any more, so that a store may
     * remove it ({@link FailedLoginStore#purge(FailedLoginsConfig, int)}):
     * no lock in force (a lock that has ended by time, or under a policy
     * without a lock, is none), no failure that counts, and no unconfirmed
     * second factor within the pause time. Failures without a lock count
     * until they are forgotten by time; without a forget time they never
     * are, so their row is kept until a success at its address or an
     * unlock. The failures of a lock that has ended count only towards the
     * lock of every address, for {@link #countingWindow(FailedLoginsConfig)}:
     * the next login at their address removes them
     * ({@link FailedLogins#admission(String, String)}). Of the row of the
     * user the store also asks that no other row of the name is left: it
     * holds the start of the count towards the lock of every address.
     *
     * @param now Current time
     * @param policy Policy
     * @return True when the row can go without changing any answer
     */
    public boolean purgeable(final Instant now, final FailedLoginsConfig policy) {
        final boolean unlocked = !this.locked() || this.lockExpired(now, policy);
        final boolean forgotten;
        if (this.failures == 0) {
            forgotten = true;
        } else if (this.locked()) {
            forgotten = this.lastFailure == null || !now.isBefore(
                this.lastFailure.plus(LoginState.countingWindow(policy))
            );
        } else {
            forgotten = policy.forgetAfterMinutes() > 0 && this.lastFailure != null
                && !now.isBefore(
                    this.lastFailure.plus(Duration.ofMinutes(policy.forgetAfterMinutes()))
                );
        }
        final boolean unpaused = this.lastUnconfirmed == null
            || !now.isBefore(
                this.lastUnconfirmed.plus(Duration.ofMinutes(policy.secondFactorPauseMinutes()))
            );
        return unlocked && forgotten && unpaused;
    }

    /**
     * Whether this address counts towards the lock of every address,
     * {@code user} being the state of the user as a whole. An address whose
     * lock is in force always counts: a guesser who moves on after each
     * lock of an address still adds up to the lock everywhere, whatever the
     * user signs in meanwhile. Another address counts while its failures
     * are recent ({@link #pending(LoginState, Instant, FailedLoginsConfig)}):
     * the last of them came after the start of the count
     * ({@link #fullLockCountStart()}: the user's last successful password
     * login or the last unlock of every address), and it is not forgotten
     * by time when a forget time is set, else less than
     * {@link #FULL_LOCK_WINDOW} old; an address whose lock has ended is one
     * of those. Without a forget time the failures of
     * an address count for its own lock until a success there or an unlock,
     * but stray typos made days apart at a few addresses, or typos with a
     * sign-in between them, must not add up to a lock everywhere.
     *
     * @param user State of the user as a whole, with the start of the count
     * @param now Current time
     * @param policy Policy
     * @return True when this address is one of the addresses the full lock
     *  counts
     */
    public boolean countsTowardsFullLock(
        final LoginState user, final Instant now, final FailedLoginsConfig policy
    ) {
        return this.locked() && !this.lockExpired(now, policy)
            || this.pending(user, now, policy);
    }

    /**
     * Whether the failures of this row keep its name pending: the logins of
     * the name are then checked, not answered from a remembered one
     * ({@link FailedLogins#pending(String)}), so that a success is counted.
     * They do while they still count: the last of them came after the start
     * of the count ({@link #fullLockCountStart()} of {@code user}) and less
     * than {@link #countingWindow(FailedLoginsConfig)} ago, which is also
     * when they are not forgotten. A stray failure at an address the user
     * never comes back to stops keeping the name pending once it is that
     * old. A lock in force keeps the name pending by itself, through the
     * locks in force {@link FailedLogins} holds; its failures need not.
     *
     * @param user State of the user as a whole, with the start of the count
     * @param now Current time
     * @param policy Policy
     * @return True when the failures of this row still count
     */
    public boolean pending(
        final LoginState user, final Instant now, final FailedLoginsConfig policy
    ) {
        return this.failedAfter(user.fullLockCountStart)
            && now.isBefore(this.lastFailure.plus(LoginState.countingWindow(policy)));
    }

    /**
     * How long after its last failure an address without a lock in force
     * can still count towards the lock of every address: the forget time
     * when one is set, else {@link #FULL_LOCK_WINDOW}. A store may use it to
     * pick the rows worth reading; whether one counts is
     * {@link #countsTowardsFullLock(LoginState, Instant, FailedLoginsConfig)}.
     *
     * @param policy Policy
     * @return Time after the last failure
     */
    public static Duration countingWindow(final FailedLoginsConfig policy) {
        final Duration res;
        if (policy.forgetAfterMinutes() > 0) {
            res = Duration.ofMinutes(policy.forgetAfterMinutes());
        } else {
            res = LoginState.FULL_LOCK_WINDOW;
        }
        return res;
    }

    /**
     * Whether the recorded lock is no longer in force: the lock was
     * switched off, or automatic unlock is on and its time has passed.
     *
     * @param now Current time
     * @param policy Policy
     * @return True when the recorded lock stops nobody any more
     */
    public boolean lockExpired(final Instant now, final FailedLoginsConfig policy) {
        return this.locked() && (
            policy.lockAfterFailures() == 0
                || policy.unlocksAutomatically() && !now.isBefore(
                    this.lockedAt.plus(Duration.ofMinutes(policy.unlockAfterMinutes()))
                )
        );
    }

    /**
     * What applies to a name that is not locked: the delay after wrong
     * passwords or the pause after unconfirmed second factors, whichever
     * ends later.
     *
     * @param now Current time
     * @param policy Policy
     * @return Open, delayed or paused
     */
    private Admission waiting(final Instant now, final FailedLoginsConfig policy) {
        final long delay = policy.delaySeconds(this.failures);
        Instant delayed = null;
        if (delay > 0L && this.lastFailure != null) {
            delayed = this.lastFailure.plusSeconds(delay);
        }
        final Instant paused = this.pausedUntil(policy);
        final Admission res;
        if (paused != null && now.isBefore(paused)
            && (delayed == null || !paused.isBefore(delayed))) {
            res = Admission.paused(LoginState.seconds(now, paused));
        } else if (delayed != null && now.isBefore(delayed)) {
            res = Admission.delayed(LoginState.seconds(now, delayed));
        } else {
            res = Admission.OPEN;
        }
        return res;
    }

    /**
     * Whether failures are on record whose last one came after a success.
     *
     * @param success Time of the success, null when none is recorded
     * @return True when there are failures and the last of them is later
     *  than the success, or no success is recorded
     */
    private boolean failedAfter(final Instant success) {
        return this.failures > 0 && this.lastFailure != null
            && (success == null || this.lastFailure.isAfter(success));
    }

    /**
     * Whole seconds from now until a time, rounded up.
     *
     * @param now Current time
     * @param until Time in the future
     * @return Seconds
     */
    private static long seconds(final Instant now, final Instant until) {
        return (Duration.between(now, until).toMillis() + 999L) / 1000L;
    }
}
