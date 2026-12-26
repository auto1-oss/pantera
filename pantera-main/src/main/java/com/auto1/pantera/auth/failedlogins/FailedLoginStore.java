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
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Keeps the failed logins of user names.
 *
 * <p>A name is counted in lower case and without surrounding spaces: a
 * directory treats those spellings as one account, and a count per spelling
 * would give an attacker a new allowance with each. A missing name, and
 * one longer than a user name can be, is not stored.</p>
 *
 * <p>A store tells its own time ({@link Seen#now()}): the rules are applied
 * with the clock of the place the counts live in, so nodes with different
 * clocks agree.</p>
 *
 * @since 2.2.15
 */
public interface FailedLoginStore {

    /**
     * Longest name that is stored.
     */
    int MAX_NAME = 255;

    /**
     * Longest client address that is stored.
     */
    int MAX_ADDRESS = 64;

    /**
     * The address of the row that holds the user as a whole: the second
     * factors that were not confirmed, and the lock for every address.
     */
    String USER_WIDE = "*";

    /**
     * Most names {@link #counted()} returns.
     */
    int MAX_COUNTED = 10_000;

    /**
     * State of a name at a client address.
     *
     * @param name User name
     * @param address Client address, {@link #USER_WIDE} for the row of the
     *  user as a whole; null or empty is the bucket of requests without a
     *  known address
     * @return The state of that row, {@link LoginState#NONE} for an unknown
     *  name or address, with the store's time; {@link Seen#fullLock()} tells
     *  whether the user is locked for every address
     */
    Seen read(String name, String address);

    /**
     * The rows of a name seen as one: every address and the row of the user
     * (see {@link #combined(Collection)}).
     *
     * @param name User name
     * @return Combined state, {@link LoginState#NONE} for a name without rows
     */
    LoginState total(String name);

    /**
     * Count one failed login at a client address. Concurrent failures of
     * one name are each counted.
     *
     * <p>When the policy has the full lock and the account lock on and the
     * name has failures that count towards it
     * ({@link LoginState#countsTowardsFullLock(LoginState, Instant, FailedLoginsConfig)}:
     * every address whose lock is in force, and the others only with failures
     * after the start of the count kept on the {@link #USER_WIDE} row) at
     * {@link FailedLoginsConfig#fullLockAddresses()} addresses or more, the
     * {@link #USER_WIDE} row is locked in the same transaction. The
     * {@link #USER_WIDE} row is the lock of the name: every change of a name
     * takes it first, so that failures, forgetting and unlocking never wait
     * for each other in a circle. The empty address counts and locks like any address but
     * does not count towards the full lock.</p>
     *
     * @param name User name
     * @param address Client address, {@link #USER_WIDE} for the user as a whole
     * @param policy Policy the failure is counted under
     * @param origin Where the login came from
     * @return The state of the address after the failure, with the store's
     *  time and whether the user is locked for every address
     */
    Seen fail(String name, String address, FailedLoginsConfig policy, LoginOrigin origin);

    /**
     * Count one sign-in whose password was accepted but whose second factor
     * was not confirmed. It is counted on the {@link #USER_WIDE} row,
     * whatever the address. The failed logins and the lock of the name, and
     * the origin of its last failed login, stay as they are. Concurrent
     * ones of one name are each counted.
     *
     * @param name User name
     * @param policy Policy it is counted under
     * @return The state after it, with the store's time
     */
    Seen unconfirmed(String name, FailedLoginsConfig policy);

    /**
     * Forget the failures, the unconfirmed second factors and the locks of a
     * name: every row of it, the full lock too.
     *
     * @param name User name
     * @return The state that was there, the rows combined
     *  (see {@link #combined(Collection)})
     */
    LoginState forget(String name);

    /**
     * Forget the row of a name at one address. The row of the user is not
     * forgotten alone: it holds the start of the count towards the full
     * lock, and {@link #unlockFullLock(String)} ends its lock without
     * bringing old failures back into that count.
     *
     * @param name User name
     * @param address Client address, as {@link #rowOf(String)} reads it
     * @return The state that was there
     * @throws IllegalArgumentException When the address is {@link #USER_WIDE}
     */
    LoginState forget(String name, String address);

    /**
     * Note a successful password login of a name from a client address, in
     * one change under the lock of the name (its {@link #USER_WIDE} row,
     * taken as a failure takes it): the row of that address is forgotten,
     * whatever it holds, and the row of the user, created when it is
     * missing, becomes {@link LoginState#succeeded(Instant)} of what it was,
     * at the store's time. That time starts the count towards the full lock
     * again: a failure before it at an address that is not locked no longer
     * counts towards it
     * ({@link LoginState#countsTowardsFullLock(LoginState, Instant, FailedLoginsConfig)}).
     * The rows of the other addresses keep their counts and their locks.
     *
     * @param name User name
     * @param address Client address of the login, null or empty when
     *  unknown; it goes through {@link #addressOf(String)}, so the row of the
     *  user is never the one forgotten
     * @return The state of the row of the user after it, with the store's
     *  time and whether the user is locked for every address
     */
    Seen succeeded(String name, String address);

    /**
     * End the lock of every address of a name, as an administrator does,
     * in one change under the lock of the name: the row of the user stays,
     * created when it is missing, and becomes
     * {@link LoginState#restarted(Instant)} at the store's time, so no lock,
     * no unconfirmed second factors, and the count towards the full lock
     * starts again: the failures of addresses before it that are not locked
     * do not count towards it again. The rows of the addresses keep their
     * counts and their locks, and a lock in force still counts.
     *
     * @param name User name
     * @return The state of the row of the user that was there
     */
    LoginState unlockFullLock(String name);

    /**
     * What is kept for a name: its count, its lock and where its last
     * failed login came from. Of several rows it is the locked one that was
     * locked first, else the one with the latest failure.
     *
     * @param name User name
     * @return The entry, empty for a name without failures
     */
    Optional<LockedName> entry(String name);

    /**
     * Rows with a recorded lock, oldest lock first: one entry per locked
     * address, and one for the user-wide lock.
     *
     * @return Locked rows
     */
    List<LockedName> locked();

    /**
     * Forget every row of every name that has a locked row.
     *
     * @return The names that were locked, each once
     */
    List<String> unlockAll();

    /**
     * Names whose logins have to be checked, not answered from a remembered
     * one: a row of the name still counts under the policy
     * ({@link LoginState#pending(LoginState, Instant, FailedLoginsConfig)}:
     * a lock in force, or failures after the start of the count that are
     * still recent), at the store's time. The most recent ones, at most
     * {@link #MAX_COUNTED}. A name whose failures are all older than that,
     * at addresses the user never came back to, is not one of them.
     *
     * @param policy Policy in force
     * @return Names in lower case, most recent failure first
     */
    List<String> counted(FailedLoginsConfig policy);

    /**
     * Remove rows that hold nothing that counts any more under the policy
     * ({@link LoginState#purgeable(Instant, FailedLoginsConfig)}), at the
     * store's time: a row of an address without a lock whose failures are
     * forgotten by time (never without a forget time), or whose lock has
     * ended by time and whose failures no longer count towards the lock of
     * every address; then the row of the user, {@link #USER_WIDE}, once no
     * other row of its name is left, since it holds the start of the count
     * towards the full lock. A row with a lock in force, one that ends by
     * time or one only an administrator ends, is never removed. Rows of
     * addresses go first, the oldest failure first.
     *
     * <p>A row that a change of its name holds at that moment is left for a
     * later purge, and a failure counted meanwhile is never lost: it comes
     * before the purge, which then leaves its row, or after it, and creates
     * the row again.</p>
     *
     * @param policy Policy in force
     * @param limit Most rows to remove
     * @return Rows removed, and the locks among them that had ended by time
     */
    Purged purge(FailedLoginsConfig policy, int limit);

    /**
     * A state with the time of the store that holds it.
     *
     * @param state State of the name
     * @param now The store's current time
     * @param fullLock Whether the user is locked for every address: the
     *  {@link #USER_WIDE} row has a recorded lock (it may have expired)
     * @since 2.2.15
     */
    record Seen(LoginState state, Instant now, boolean fullLock) {
    }

    /**
     * The spelling a client address is counted under. A caller that has an
     * address taken from a request passes it through here: the address
     * {@link #USER_WIDE} is not one a client can have, so it becomes the
     * empty address and never reaches the row of the user.
     *
     * @param raw Address as it was sent, may be null
     * @return Address without surrounding spaces, cut to {@link #MAX_ADDRESS};
     *  empty when it is missing or is {@link #USER_WIDE}
     */
    static String addressOf(final String raw) {
        String res = "";
        if (raw != null) {
            final String stripped = raw.strip();
            if (!FailedLoginStore.USER_WIDE.equals(stripped)) {
                if (stripped.length() > FailedLoginStore.MAX_ADDRESS) {
                    res = stripped.substring(0, FailedLoginStore.MAX_ADDRESS);
                } else {
                    res = stripped;
                }
            }
        }
        return res;
    }

    /**
     * The row an address given to a store names: {@link #USER_WIDE} for
     * exactly that constant (a caller that means the user), else the address
     * as {@link #addressOf(String)} spells it.
     *
     * @param address Address given to a store method
     * @return Address of the row
     */
    static String rowOf(final String address) {
        final String res;
        if (FailedLoginStore.USER_WIDE.equals(address)) {
            res = FailedLoginStore.USER_WIDE;
        } else {
            res = FailedLoginStore.addressOf(address);
        }
        return res;
    }

    /**
     * Refuse the row of the user where only an address may be named.
     *
     * @param row Row an address names, as {@link #rowOf(String)} reads it
     * @throws IllegalArgumentException When it is {@link #USER_WIDE}
     */
    static void notUserWide(final String row) {
        if (FailedLoginStore.USER_WIDE.equals(row)) {
            throw new IllegalArgumentException(
                "The row of the user is not forgotten alone: unlockFullLock ends its lock"
            );
        }
    }

    /**
     * The state of a name that is kept in several rows, seen as one: the
     * failures added up, the earliest lock, the latest failure, the most
     * unconfirmed second factors, the latest start of the count towards the
     * full lock.
     *
     * @param rows States of the rows
     * @return Combined state, {@link LoginState#NONE} for no rows
     */
    static LoginState combined(final Collection<LoginState> rows) {
        long failures = 0L;
        Instant last = null;
        Instant lock = null;
        int unconfirmed = 0;
        Instant lastUnconfirmed = null;
        Instant start = null;
        for (final LoginState row : rows) {
            if (row.fullLockCountStart() != null
                && (start == null || row.fullLockCountStart().isAfter(start))) {
                start = row.fullLockCountStart();
            }
            failures += row.failures();
            if (row.lastFailure() != null && (last == null || row.lastFailure().isAfter(last))) {
                last = row.lastFailure();
            }
            if (row.lockedAt() != null && (lock == null || row.lockedAt().isBefore(lock))) {
                lock = row.lockedAt();
            }
            if (row.unconfirmed() > unconfirmed) {
                unconfirmed = row.unconfirmed();
            }
            if (row.lastUnconfirmed() != null
                && (lastUnconfirmed == null || row.lastUnconfirmed().isAfter(lastUnconfirmed))) {
                lastUnconfirmed = row.lastUnconfirmed();
            }
        }
        return new LoginState(
            (int) Math.min(failures, Integer.MAX_VALUE), last, lock, unconfirmed, lastUnconfirmed,
            start
        );
    }

    /**
     * The spelling a name is counted under.
     *
     * @since 2.2.15
     */
    final class Counted {

        /**
         * User name as it was sent.
         */
        private final String raw;

        /**
         * Ctor.
         *
         * @param name User name as it was sent
         */
        public Counted(final String name) {
            this.raw = name;
        }

        /**
         * The counted spelling.
         *
         * @return Lower-case name without surrounding spaces, empty when
         *  the name is missing or too long to be a user
         */
        public Optional<String> name() {
            Optional<String> res = Optional.empty();
            if (this.raw != null) {
                final String name = this.raw.strip().toLowerCase(Locale.ROOT);
                if (!name.isEmpty() && name.length() <= FailedLoginStore.MAX_NAME) {
                    res = Optional.of(name);
                }
            }
            return res;
        }
    }

    /**
     * What a purge removed.
     *
     * @param rows Rows removed
     * @param ended Locks among them that had ended by time, which no login
     *  of their name has seen ended: an unlock to record
     * @since 2.2.21
     */
    record Purged(int rows, List<Purged.Ended> ended) {

        /**
         * Nothing removed.
         */
        public static final Purged NONE = new Purged(0, List.of());

        /**
         * Copy the list.
         *
         * @param rows Rows removed
         * @param ended Locks that had ended
         */
        public Purged {
            ended = List.copyOf(ended);
        }

        /**
         * A lock that had ended by time.
         *
         * @param name Counted name
         * @param address Address of its row, {@link FailedLoginStore#USER_WIDE}
         *  for the lock of every address
         * @since 2.2.21
         */
        public record Ended(String name, String address) {
        }
    }
}
