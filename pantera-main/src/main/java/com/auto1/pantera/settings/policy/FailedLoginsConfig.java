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
package com.auto1.pantera.settings.policy;

/**
 * Policy for failed password logins: a delay that grows with the number
 * of failures, then an account lock.
 *
 * <p>The delay follows the temporary login suspension of JFrog Artifactory:
 * from the configured failure on, logins for the user are refused for
 * {@code first delay x failures squared} seconds, up to the longest delay.
 * The lock follows its user lock policy: after the configured number of
 * failures the user is locked until an admin unlocks it, or until the
 * automatic unlock time has passed when one is set.</p>
 *
 * <p>A sign-in whose password was accepted but whose second factor was not
 * confirmed (a push denied or not answered, a wrong code) is not a failed
 * login: it neither delays nor locks. After the configured number of them,
 * each within the pause time of the previous one, password sign-in of the
 * user is paused for that time, so that no further push reaches the
 * user's phone.</p>
 *
 * <p>Every value is an admin setting (card "Failed logins", keys
 * {@code failed_logins_*} in {@code auth_settings}).</p>
 *
 * @param delayFromFailure Failure number from which logins are delayed,
 *  0 for no delay
 * @param firstDelaySeconds Unit of the delay, in seconds
 * @param maxDelaySeconds Longest delay, in seconds
 * @param lockAfterFailures Failures after which the user is locked, 0 for
 *  no lock
 * @param unlockAfterMinutes Minutes after which a lock ends by itself, 0
 *  when only an admin unlocks
 * @param forgetAfterMinutes Minutes without a new failure after which the
 *  count starts again, 0 when failures are never forgotten by time. It ends
 *  no lock
 * @param countRejectedKeys Whether a rejected API key counts as a failed
 *  login
 * @param lockAllCredentials Whether a lock blocks every credential of the
 *  user (password, API keys, sessions, an identity provider's button), or
 *  password sign-in only
 * @param secondFactorLimit Sign-ins with an unconfirmed second factor after
 *  which password sign-in of the user is paused, 0 for no pause. Such a
 *  sign-in is never a failed login: it neither delays nor locks
 * @param secondFactorPauseMinutes Minutes the pause lasts; unconfirmed
 *  sign-ins count while each comes within this time of the previous one
 * @param fullLockEnabled Whether failures from several client addresses lock
 *  the user for every address
 * @param fullLockAddresses Distinct client addresses with failures after which
 *  the user is locked for every address (2 to 100)
 * @since 2.2.15
 */
public record FailedLoginsConfig(
    int delayFromFailure,
    int firstDelaySeconds,
    int maxDelaySeconds,
    int lockAfterFailures,
    int unlockAfterMinutes,
    int forgetAfterMinutes,
    boolean countRejectedKeys,
    boolean lockAllCredentials,
    int secondFactorLimit,
    int secondFactorPauseMinutes,
    boolean fullLockEnabled,
    int fullLockAddresses
) {

    /**
     * Default for locking a user for every address.
     */
    public static final boolean DEFAULT_FULL_LOCK = true;

    /**
     * Default number of addresses that lock a user for every address.
     */
    public static final int DEFAULT_FULL_LOCK_ADDRESSES = 3;

    /**
     * Most addresses a setting may name.
     */
    public static final int MAX_FULL_LOCK_ADDRESSES = 100;

    /**
     * Fewest addresses a setting may name.
     */
    public static final int MIN_FULL_LOCK_ADDRESSES = 2;

    /**
     * Default failure number from which logins are delayed.
     */
    public static final int DEFAULT_DELAY_FROM = 2;

    /**
     * Default delay unit, in seconds.
     */
    public static final int DEFAULT_FIRST_DELAY = 1;

    /**
     * Default longest delay, in seconds.
     */
    public static final int DEFAULT_MAX_DELAY = 60;

    /**
     * Default number of failures after which the user is locked.
     */
    public static final int DEFAULT_LOCK_AFTER = 3;

    /**
     * Default automatic unlock time: none, only an admin unlocks.
     */
    public static final int DEFAULT_UNLOCK_AFTER = 0;

    /**
     * Highest failure number a setting may name.
     */
    public static final int MAX_FAILURES = 100;

    /**
     * Longest delay unit, in seconds.
     */
    public static final int MAX_FIRST_DELAY = 60;

    /**
     * Longest delay a setting may name, in seconds.
     */
    public static final int MAX_MAX_DELAY = 3600;

    /**
     * Longest automatic unlock time, in minutes.
     */
    public static final int MAX_UNLOCK_AFTER = 1440;

    /**
     * Default forget time: none, failures count until a successful
     * password login or an unlock.
     */
    public static final int DEFAULT_FORGET_AFTER = 0;

    /**
     * Longest forget time, in minutes (30 days).
     */
    public static final int MAX_FORGET_AFTER = 43_200;

    /**
     * Default number of unconfirmed second factors that pause sign-in.
     */
    public static final int DEFAULT_SECOND_FACTOR_LIMIT = 5;

    /**
     * Default pause after unconfirmed second factors, in minutes.
     */
    public static final int DEFAULT_SECOND_FACTOR_PAUSE = 15;

    /**
     * Longest pause after unconfirmed second factors, in minutes.
     */
    public static final int MAX_SECOND_FACTOR_PAUSE = 1440;

    /**
     * Ctor.
     */
    public FailedLoginsConfig {
        FailedLoginsConfig.inRange(
            "failed_logins_delay_from_failure", delayFromFailure, 0,
            FailedLoginsConfig.MAX_FAILURES
        );
        FailedLoginsConfig.inRange(
            "failed_logins_first_delay_seconds", firstDelaySeconds, 1,
            FailedLoginsConfig.MAX_FIRST_DELAY
        );
        FailedLoginsConfig.inRange(
            "failed_logins_max_delay_seconds", maxDelaySeconds, 1,
            FailedLoginsConfig.MAX_MAX_DELAY
        );
        if (maxDelaySeconds < firstDelaySeconds) {
            throw new IllegalArgumentException(
                "failed_logins_max_delay_seconds must not be less than"
                    + " failed_logins_first_delay_seconds"
            );
        }
        FailedLoginsConfig.inRange(
            "failed_logins_lock_after", lockAfterFailures, 0,
            FailedLoginsConfig.MAX_FAILURES
        );
        FailedLoginsConfig.inRange(
            "failed_logins_unlock_after_minutes", unlockAfterMinutes, 0,
            FailedLoginsConfig.MAX_UNLOCK_AFTER
        );
        FailedLoginsConfig.inRange(
            "failed_logins_forget_after_minutes", forgetAfterMinutes, 0,
            FailedLoginsConfig.MAX_FORGET_AFTER
        );
        FailedLoginsConfig.inRange(
            "failed_logins_second_factor_limit", secondFactorLimit, 0,
            FailedLoginsConfig.MAX_FAILURES
        );
        FailedLoginsConfig.inRange(
            "failed_logins_second_factor_pause_minutes", secondFactorPauseMinutes, 1,
            FailedLoginsConfig.MAX_SECOND_FACTOR_PAUSE
        );
        FailedLoginsConfig.inRange(
            "failed_logins_full_lock_addresses", fullLockAddresses,
            FailedLoginsConfig.MIN_FULL_LOCK_ADDRESSES,
            FailedLoginsConfig.MAX_FULL_LOCK_ADDRESSES
        );
    }

    /**
     * Policy that locks a user for every address after the default number
     * of addresses.
     *
     * @param delayFromFailure Failure number from which logins are delayed
     * @param firstDelaySeconds Unit of the delay, in seconds
     * @param maxDelaySeconds Longest delay, in seconds
     * @param lockAfterFailures Failures after which the user is locked
     * @param unlockAfterMinutes Minutes after which a lock ends by itself
     * @param forgetAfterMinutes Minutes after which failures are forgotten
     * @param countRejectedKeys Whether a rejected API key counts
     * @param lockAllCredentials Whether a lock blocks every credential
     * @param secondFactorLimit Unconfirmed second factors that pause sign-in
     * @param secondFactorPauseMinutes Minutes the pause lasts
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public FailedLoginsConfig(
        final int delayFromFailure, final int firstDelaySeconds, final int maxDelaySeconds,
        final int lockAfterFailures, final int unlockAfterMinutes,
        final int forgetAfterMinutes, final boolean countRejectedKeys,
        final boolean lockAllCredentials, final int secondFactorLimit,
        final int secondFactorPauseMinutes
    ) {
        this(
            delayFromFailure, firstDelaySeconds, maxDelaySeconds, lockAfterFailures,
            unlockAfterMinutes, forgetAfterMinutes, countRejectedKeys, lockAllCredentials,
            secondFactorLimit, secondFactorPauseMinutes,
            FailedLoginsConfig.DEFAULT_FULL_LOCK, FailedLoginsConfig.DEFAULT_FULL_LOCK_ADDRESSES
        );
    }

    /**
     * Policy with the default pause after unconfirmed second factors.
     *
     * @param delayFromFailure Failure number from which logins are delayed
     * @param firstDelaySeconds Unit of the delay, in seconds
     * @param maxDelaySeconds Longest delay, in seconds
     * @param lockAfterFailures Failures after which the user is locked
     * @param unlockAfterMinutes Minutes after which a lock ends by itself
     * @param forgetAfterMinutes Minutes after which failures are forgotten
     * @param countRejectedKeys Whether a rejected API key counts
     * @param lockAllCredentials Whether a lock blocks every credential
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public FailedLoginsConfig(
        final int delayFromFailure, final int firstDelaySeconds, final int maxDelaySeconds,
        final int lockAfterFailures, final int unlockAfterMinutes,
        final int forgetAfterMinutes, final boolean countRejectedKeys,
        final boolean lockAllCredentials
    ) {
        this(
            delayFromFailure, firstDelaySeconds, maxDelaySeconds, lockAfterFailures,
            unlockAfterMinutes, forgetAfterMinutes, countRejectedKeys, lockAllCredentials,
            FailedLoginsConfig.DEFAULT_SECOND_FACTOR_LIMIT,
            FailedLoginsConfig.DEFAULT_SECOND_FACTOR_PAUSE,
            FailedLoginsConfig.DEFAULT_FULL_LOCK, FailedLoginsConfig.DEFAULT_FULL_LOCK_ADDRESSES
        );
    }

    /**
     * Policy whose lock blocks every credential, the default.
     *
     * @param delayFromFailure Failure number from which logins are delayed
     * @param firstDelaySeconds Unit of the delay, in seconds
     * @param maxDelaySeconds Longest delay, in seconds
     * @param lockAfterFailures Failures after which the user is locked
     * @param unlockAfterMinutes Minutes after which a lock ends by itself
     * @param forgetAfterMinutes Minutes after which failures are forgotten
     * @param countRejectedKeys Whether a rejected API key counts
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public FailedLoginsConfig(
        final int delayFromFailure, final int firstDelaySeconds, final int maxDelaySeconds,
        final int lockAfterFailures, final int unlockAfterMinutes,
        final int forgetAfterMinutes, final boolean countRejectedKeys
    ) {
        this(
            delayFromFailure, firstDelaySeconds, maxDelaySeconds, lockAfterFailures,
            unlockAfterMinutes, forgetAfterMinutes, countRejectedKeys, true
        );
    }

    /**
     * The defaults: delay from the second failure, one second unit, one
     * minute at most, lock after three failures, only an admin unlocks,
     * failures never forgotten by time, rejected API keys not counted, a
     * lock blocks every credential; password sign-in paused for 15 minutes
     * after five unconfirmed second factors.
     *
     * @return Default policy
     */
    public static FailedLoginsConfig defaults() {
        return new FailedLoginsConfig(
            FailedLoginsConfig.DEFAULT_DELAY_FROM, FailedLoginsConfig.DEFAULT_FIRST_DELAY,
            FailedLoginsConfig.DEFAULT_MAX_DELAY, FailedLoginsConfig.DEFAULT_LOCK_AFTER,
            FailedLoginsConfig.DEFAULT_UNLOCK_AFTER, FailedLoginsConfig.DEFAULT_FORGET_AFTER,
            false, true, FailedLoginsConfig.DEFAULT_SECOND_FACTOR_LIMIT,
            FailedLoginsConfig.DEFAULT_SECOND_FACTOR_PAUSE,
            FailedLoginsConfig.DEFAULT_FULL_LOCK, FailedLoginsConfig.DEFAULT_FULL_LOCK_ADDRESSES
        );
    }

    /**
     * This policy with another pause after unconfirmed second factors.
     *
     * @param limit Unconfirmed second factors that pause sign-in, 0 for none
     * @param pause Minutes the pause lasts
     * @return Policy
     */
    public FailedLoginsConfig withSecondFactor(final int limit, final int pause) {
        return new FailedLoginsConfig(
            this.delayFromFailure, this.firstDelaySeconds, this.maxDelaySeconds,
            this.lockAfterFailures, this.unlockAfterMinutes, this.forgetAfterMinutes,
            this.countRejectedKeys, this.lockAllCredentials, limit, pause,
            this.fullLockEnabled, this.fullLockAddresses
        );
    }

    /**
     * How long logins are refused after the given number of failures.
     *
     * @param failures Failures counted for the user
     * @return Seconds, 0 for no delay
     */
    public long delaySeconds(final int failures) {
        final long delay;
        if (this.delayFromFailure == 0 || failures < this.delayFromFailure) {
            delay = 0L;
        } else {
            final long squared = (long) failures * failures;
            if (squared >= this.maxDelaySeconds) {
                // Also keeps the product below from overflowing.
                delay = this.maxDelaySeconds;
            } else {
                delay = Math.min(this.maxDelaySeconds, this.firstDelaySeconds * squared);
            }
        }
        return delay;
    }

    /**
     * Whether the given number of failures locks the user.
     *
     * @param failures Failures counted for the user
     * @return True when the lock is on and the limit is reached
     */
    public boolean locks(final int failures) {
        return this.lockAfterFailures > 0 && failures >= this.lockAfterFailures;
    }

    /**
     * Whether the given number of unconfirmed second factors pauses
     * password sign-in.
     *
     * @param unconfirmed Unconfirmed second factors counted for the user
     * @return True when the pause is on and the limit is reached
     */
    public boolean pauses(final int unconfirmed) {
        return this.secondFactorLimit > 0 && unconfirmed >= this.secondFactorLimit;
    }

    /**
     * Whether a lock ends by itself.
     *
     * @return True when an automatic unlock time is set
     */
    public boolean unlocksAutomatically() {
        return this.unlockAfterMinutes > 0;
    }

    private static void inRange(final String key, final int value, final int min, final int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                String.format("%s must be between %d and %d", key, min, max)
            );
        }
    }
}
