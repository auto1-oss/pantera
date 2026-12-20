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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/**
 * Failed logins kept in the {@code login_failures} table, so every node
 * counts the same failures and a restart forgets none.
 *
 * <p>A row is kept per name and client address; the row of address
 * {@link FailedLoginStore#USER_WIDE} holds the user as a whole and is the lock
 * of the name. A failure is counted in one transaction that locks the
 * user-wide row, creating it when it is missing, and then the row of its
 * address: concurrent failures, on one node or on several, are each counted,
 * and the failure that completes the set of addresses sees the others.
 * A success, the unlock of every address, forgetting a name and unlocking
 * every name take the user-wide row the same way first, so transactions do
 * not wait for each other in a circle, a full lock set meanwhile is not
 * left behind, and a failure is either before a success or an unlock or
 * after it. The start of the count towards the
 * full lock (the last success, or the last unlock of every address) is
 * kept on the user-wide row ({@code full_lock_count_start}). All times are
 * the database's ({@code clock_timestamp()}), never a node's.</p>
 *
 * @since 2.2.15
 */
public final class DbFailedLoginStore implements FailedLoginStore {

    /**
     * Reads the state of a name at an address with the database time,
     * whether the row exists or not, and whether the user-wide row is locked.
     */
    private static final String READ = String.join(
        " ",
        "SELECT clock_timestamp() AS now, f.failures, f.last_failure_at, f.locked_at,",
        "f.second_factor_failures, f.last_second_factor_at, f.full_lock_count_start,",
        "COALESCE((SELECT w.locked_at IS NOT NULL FROM login_failures w",
        "WHERE w.username = ? AND w.address = '*'), FALSE) AS full_lock",
        "FROM (SELECT 1) one LEFT JOIN login_failures f ON f.username = ? AND f.address = ?"
    );

    /**
     * Creates the row of a name at an address when it is missing, locks it
     * and reads it with the database time. One statement: a row that a
     * concurrent forget deletes meanwhile is created again, never missing
     * after the lock.
     */
    private static final String LOCK = String.join(
        " ",
        "INSERT INTO login_failures (username, address) VALUES (?, ?)",
        "ON CONFLICT (username, address) DO UPDATE SET username = EXCLUDED.username",
        "RETURNING clock_timestamp() AS now, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start"
    );

    /**
     * Reads every row of a name.
     */
    private static final String TOTAL = String.join(
        " ",
        "SELECT failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start",
        "FROM login_failures WHERE username = ?"
    );

    /**
     * Writes the state of a failed login.
     */
    private static final String WRITE = String.join(
        " ",
        "UPDATE login_failures SET failures = ?, last_failure_at = ?, locked_at = ?,",
        "client_ip = ?, user_agent = ?, sign_in_path = ?, credential = ?",
        "WHERE username = ? AND address = ?"
    );

    /**
     * Writes the unconfirmed second factors of a name.
     */
    private static final String WRITE_UNCONFIRMED = String.join(
        " ",
        "UPDATE login_failures SET second_factor_failures = ?, last_second_factor_at = ?",
        "WHERE username = ? AND address = '*'"
    );

    /**
     * Rows of a name that can count towards the full lock: with failures,
     * not the empty address and not the user-wide row. Whether they are
     * locked or recent enough to count (after the start of the count kept
     * on the user-wide row, among other things), is the rule of
     * {@link LoginState}, applied to what this returns.
     */
    private static final String ADDRESSES = String.join(
        " ",
        "SELECT failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start",
        "FROM login_failures",
        "WHERE username = ? AND address NOT IN ('*', '') AND failures > 0"
    );

    /**
     * Locks the user-wide row of a name, the lock of the name, when it
     * exists. Enough for removing one row: a full lock set meanwhile is the
     * state that follows, not one left behind.
     */
    private static final String NAME_LOCK =
        "SELECT 1 FROM login_failures WHERE username = ? AND address = '*' FOR UPDATE";

    /**
     * Names with a locked row, in the order their locks are taken.
     */
    private static final String LOCKED_NAMES = String.join(
        " ",
        "SELECT DISTINCT username FROM login_failures",
        "WHERE locked_at IS NOT NULL ORDER BY username"
    );

    /**
     * Removes every row of a name, if it still has a locked row.
     */
    private static final String UNLOCK = String.join(
        " ",
        "DELETE FROM login_failures WHERE username = ? AND EXISTS",
        "(SELECT 1 FROM login_failures l WHERE l.username = ? AND l.locked_at IS NOT NULL)"
    );

    /**
     * Locks the user for every address.
     */
    private static final String FULL_LOCK = String.join(
        " ",
        "UPDATE login_failures SET locked_at = ?, client_ip = ?, user_agent = ?,",
        "sign_in_path = ?, credential = ?",
        "WHERE username = ? AND address = '*'"
    );

    /**
     * Removes all rows of a name and hands back what they held.
     */
    private static final String FORGET = String.join(
        " ",
        "DELETE FROM login_failures WHERE username = ?",
        "RETURNING failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start"
    );

    /**
     * Writes the state of the user-wide row of a name: after a successful
     * login (which leaves a lock as it is) or the unlock of every address.
     */
    private static final String WRITE_USER = String.join(
        " ",
        "UPDATE login_failures SET failures = ?, last_failure_at = ?, locked_at = ?,",
        "second_factor_failures = ?, last_second_factor_at = ?, full_lock_count_start = ?",
        "WHERE username = ? AND address = '*'"
    );

    /**
     * Removes the row of a name at an address and hands back what it held.
     */
    private static final String FORGET_ONE = String.join(
        " ",
        "DELETE FROM login_failures WHERE username = ? AND address = ?",
        "RETURNING failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start"
    );

    /**
     * Lists the locked rows.
     */
    private static final String LOCKED = String.join(
        " ",
        "SELECT username, address, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start,",
        "client_ip, user_agent, sign_in_path, credential",
        "FROM login_failures WHERE locked_at IS NOT NULL",
        "ORDER BY locked_at, username, address"
    );

    /**
     * Reads the row of one name that is locked first, else failed last. A
     * user-wide row with no failure and no lock (one that holds only the
     * start of the count or second factors) is no entry.
     */
    private static final String ENTRY = String.join(
        " ",
        "SELECT username, address, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at, full_lock_count_start,",
        "client_ip, user_agent, sign_in_path, credential",
        "FROM login_failures WHERE username = ?",
        "AND (address <> '*' OR failures > 0 OR locked_at IS NOT NULL)",
        "ORDER BY (locked_at IS NULL), locked_at, last_failure_at DESC NULLS LAST, address",
        "LIMIT 1"
    );

    /**
     * Names whose failures still count, as the database sees them: a failure
     * after the start of the count of the user and within the given number
     * of seconds ({@link LoginState#countingWindow(FailedLoginsConfig)}) on
     * the database clock. One line per name with its latest such failure,
     * the start of its count and the database time; most recent first, at
     * most the given number of names. A name with only a lock in force is
     * left to the list of locks. {@link LoginState#pending} decides on what
     * this returns.
     */
    private static final String COUNTED = String.join(
        " ",
        "WITH t AS (SELECT clock_timestamp() AS now)",
        "SELECT f.username, MAX(f.last_failure_at) AS last_failure_at,",
        "w.full_lock_count_start AS user_count_start, t.now",
        "FROM login_failures f CROSS JOIN t",
        "LEFT JOIN login_failures w ON w.username = f.username AND w.address = '*'",
        "WHERE f.failures > 0",
        "AND f.last_failure_at > t.now - make_interval(secs => ?)",
        "AND f.last_failure_at > COALESCE(w.full_lock_count_start, '-infinity'::timestamptz)",
        "GROUP BY f.username, w.full_lock_count_start, t.now",
        "ORDER BY MAX(f.last_failure_at) DESC, f.username LIMIT ?"
    );

    /**
     * Rows of addresses that the purge may remove, as the database sees
     * them, on the database clock: failures, the last of them at least the
     * counting window ago ({@link LoginState#countingWindow}), and either no
     * lock when a forget time is set (the window is then the forget time),
     * or a lock that ended by time (when locks end by time). The oldest
     * failure first, at most the given number, each locked for the purge; a
     * row that another change holds is skipped, so the purge never waits
     * for a sign-in. {@link LoginState#purgeable} decides on what this
     * returns. Served by {@code idx_login_failures_last_failure} (V160).
     */
    private static final String SPENT_ADDRESSES = String.join(
        " ",
        "WITH t AS (SELECT clock_timestamp() AS now)",
        "SELECT f.username, f.address, f.failures, f.last_failure_at, f.locked_at,",
        "f.second_factor_failures, f.last_second_factor_at, f.full_lock_count_start, t.now",
        "FROM login_failures f CROSS JOIN t",
        "WHERE f.address <> '*' AND f.failures > 0",
        "AND f.last_failure_at <= t.now - make_interval(secs => ?)",
        "AND ((f.locked_at IS NULL AND ?)",
        "OR (? AND f.locked_at <= t.now - make_interval(secs => ?)))",
        "ORDER BY f.last_failure_at LIMIT ?",
        "FOR UPDATE OF f SKIP LOCKED"
    );

    /**
     * Removes rows by name and address, and hands back which held a lock.
     */
    private static final String REMOVE_ADDRESSES = String.join(
        " ",
        "DELETE FROM login_failures f",
        "USING unnest(CAST(? AS VARCHAR[]), CAST(? AS VARCHAR[])) AS d(username, address)",
        "WHERE f.username = d.username AND f.address = d.address",
        "RETURNING f.username, f.address, f.locked_at IS NOT NULL AS locked"
    );

    /**
     * Rows of users that the purge may remove: no other row of the name,
     * no failure or only old ones (as for {@link #SPENT_ADDRESSES}), no lock
     * in force and no unconfirmed second factor within the pause time, on
     * the database clock. At most
     * the given number, each locked for the purge, as a change of the name
     * locks it first; a row that another change holds is skipped.
     * {@link LoginState#purgeable} decides on what this returns.
     */
    private static final String SPENT_USERS = String.join(
        " ",
        "WITH t AS (SELECT clock_timestamp() AS now)",
        "SELECT w.username, w.failures, w.last_failure_at, w.locked_at,",
        "w.second_factor_failures, w.last_second_factor_at, w.full_lock_count_start, t.now",
        "FROM login_failures w CROSS JOIN t",
        "WHERE w.address = '*'",
        "AND (w.failures = 0 OR (w.last_failure_at <= t.now - make_interval(secs => ?)",
        "AND (w.locked_at IS NOT NULL OR ?)))",
        "AND (w.locked_at IS NULL OR (? AND w.locked_at <= t.now - make_interval(secs => ?)))",
        "AND (w.last_second_factor_at IS NULL",
        "OR w.last_second_factor_at <= t.now - make_interval(secs => ?))",
        "AND NOT EXISTS (SELECT 1 FROM login_failures o",
        "WHERE o.username = w.username AND o.address <> '*')",
        "ORDER BY w.username LIMIT ?",
        "FOR UPDATE OF w SKIP LOCKED"
    );

    /**
     * Removes rows of users by name, while the name still has no other row.
     * A statement of its own after {@link #SPENT_USERS} took their locks: it
     * sees every row of an address committed before, and no change of the
     * name can add one while the lock is held.
     */
    private static final String REMOVE_USERS = String.join(
        " ",
        "DELETE FROM login_failures w",
        "WHERE w.address = '*' AND w.username = ANY(CAST(? AS VARCHAR[]))",
        "AND NOT EXISTS (SELECT 1 FROM login_failures o",
        "WHERE o.username = w.username AND o.address <> '*')",
        "RETURNING w.username, w.address, w.locked_at IS NOT NULL AS locked"
    );

    /**
     * Whether a name has a row.
     */
    private static final String EXISTS =
        "SELECT 1 FROM login_failures WHERE username = ? LIMIT 1";

    /**
     * Database.
     */
    private final DataSource source;

    /**
     * Ctor.
     *
     * @param source Database
     */
    public DbFailedLoginStore(final DataSource source) {
        this.source = source;
    }

    @Override
    public Seen read(final String name, final String address) {
        // An uncounted name still gets the database's time: the key no row has.
        final String key = new Counted(name).name().orElse("");
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.READ)) {
            stmt.setString(1, key);
            stmt.setString(2, key);
            stmt.setString(3, FailedLoginStore.rowOf(address));
            try (ResultSet res = stmt.executeQuery()) {
                if (!res.next()) {
                    throw new IllegalStateException("The database did not tell its time");
                }
                return DbFailedLoginStore.seen(res, res.getBoolean("full_lock"));
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to read the failed logins of a user", err);
        }
    }

    @Override
    public LoginState total(final String name) {
        final Optional<String> counted = new Counted(name).name();
        final List<LoginState> rows = new ArrayList<>(4);
        if (counted.isPresent()) {
            try (Connection conn = this.source.getConnection();
                PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.TOTAL)) {
                stmt.setString(1, counted.get());
                try (ResultSet res = stmt.executeQuery()) {
                    while (res.next()) {
                        rows.add(DbFailedLoginStore.state(res));
                    }
                }
            } catch (final SQLException err) {
                throw new IllegalStateException(
                    "Failed to read the failed logins of a user", err
                );
            }
        }
        return FailedLoginStore.combined(rows);
    }

    @Override
    public Seen fail(
        final String name, final String address, final FailedLoginsConfig policy,
        final LoginOrigin origin
    ) {
        final Optional<String> counted = new Counted(name).name();
        final Seen res;
        if (counted.isPresent()) {
            final String key = counted.get();
            final String addr = FailedLoginStore.rowOf(address);
            res = this.transaction(
                conn -> {
                    // The row of the user is the lock of the name, taken first
                    // by every change of the name.
                    final Seen wide = DbFailedLoginStore.lock(
                        conn, key, FailedLoginStore.USER_WIDE
                    );
                    final Seen before;
                    if (FailedLoginStore.USER_WIDE.equals(addr)) {
                        before = wide;
                    } else {
                        before = DbFailedLoginStore.lock(conn, key, addr);
                    }
                    final LoginState after = before.state().failed(before.now(), policy);
                    DbFailedLoginStore.write(conn, key, addr, after, origin);
                    final boolean full;
                    if (FailedLoginStore.USER_WIDE.equals(addr)) {
                        full = after.locked();
                    } else {
                        full = DbFailedLoginStore.fullLock(
                            conn, key, addr, wide.state(), before.now(), policy, origin
                        );
                    }
                    return new Seen(after, before.now(), full);
                },
                "Failed to count a failed login"
            );
        } else {
            res = new Seen(
                LoginState.NONE, this.read("", FailedLoginStore.USER_WIDE).now(), false
            );
        }
        return res;
    }

    @Override
    public Seen unconfirmed(final String name, final FailedLoginsConfig policy) {
        final Optional<String> counted = new Counted(name).name();
        final Seen res;
        if (counted.isPresent()) {
            final String key = counted.get();
            res = this.transaction(
                conn -> {
                    final Seen before = DbFailedLoginStore.lock(
                        conn, key, FailedLoginStore.USER_WIDE
                    );
                    final LoginState after = before.state().unconfirmed(before.now(), policy);
                    try (PreparedStatement stmt =
                        conn.prepareStatement(DbFailedLoginStore.WRITE_UNCONFIRMED)) {
                        stmt.setInt(1, after.unconfirmed());
                        stmt.setTimestamp(
                            2, DbFailedLoginStore.timestamp(after.lastUnconfirmed())
                        );
                        stmt.setString(3, key);
                        stmt.executeUpdate();
                    }
                    return new Seen(after, before.now(), after.locked());
                },
                "Failed to count an unconfirmed second factor"
            );
        } else {
            res = new Seen(
                LoginState.NONE, this.read("", FailedLoginStore.USER_WIDE).now(), false
            );
        }
        return res;
    }

    @Override
    public LoginState forget(final String name) {
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            state = FailedLoginStore.combined(
                this.transaction(
                    conn -> {
                        // Created when missing: a failure that sets the full
                        // lock meanwhile waits for it, and is not left behind.
                        DbFailedLoginStore.lock(conn, counted.get(), FailedLoginStore.USER_WIDE);
                        return DbFailedLoginStore.removed(
                            conn, DbFailedLoginStore.FORGET, counted.get(), null
                        );
                    },
                    "Failed to forget the failed logins of a user"
                )
            );
        }
        return state;
    }

    @Override
    public LoginState forget(final String name, final String address) {
        final String addr = FailedLoginStore.rowOf(address);
        FailedLoginStore.notUserWide(addr);
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            state = FailedLoginStore.combined(
                this.transaction(
                    conn -> {
                        DbFailedLoginStore.nameLock(conn, counted.get());
                        return DbFailedLoginStore.removed(
                            conn, DbFailedLoginStore.FORGET_ONE, counted.get(), addr
                        );
                    },
                    "Failed to forget the failed logins of a user at an address"
                )
            );
        }
        return state;
    }

    @Override
    public Seen succeeded(final String name, final String address) {
        final Optional<String> counted = new Counted(name).name();
        final Seen res;
        if (counted.isPresent()) {
            final String key = counted.get();
            final String addr = FailedLoginStore.addressOf(address);
            res = this.transaction(
                conn -> {
                    // Taken as by a failure: a failure at another address
                    // waits, and its time is after the time of the success.
                    final Seen wide = DbFailedLoginStore.lock(
                        conn, key, FailedLoginStore.USER_WIDE
                    );
                    DbFailedLoginStore.removed(conn, DbFailedLoginStore.FORGET_ONE, key, addr);
                    final LoginState after = wide.state().succeeded(wide.now());
                    if (!after.equals(wide.state())) {
                        DbFailedLoginStore.writeUser(conn, key, after);
                    }
                    return new Seen(after, wide.now(), after.locked());
                },
                "Failed to note a successful login"
            );
        } else {
            res = new Seen(
                LoginState.NONE, this.read("", FailedLoginStore.USER_WIDE).now(), false
            );
        }
        return res;
    }

    @Override
    public LoginState unlockFullLock(final String name) {
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            final String key = counted.get();
            state = this.transaction(
                conn -> {
                    LoginState was = LoginState.NONE;
                    // Under the lock of the name, when it has one: a name
                    // without rows gets none.
                    DbFailedLoginStore.nameLock(conn, key);
                    if (DbFailedLoginStore.exists(conn, key)) {
                        final Seen wide = DbFailedLoginStore.lock(
                            conn, key, FailedLoginStore.USER_WIDE
                        );
                        DbFailedLoginStore.writeUser(
                            conn, key, wide.state().restarted(wide.now())
                        );
                        was = wide.state();
                    }
                    return was;
                },
                "Failed to unlock a user at every address"
            );
        }
        return state;
    }

    @Override
    public Optional<LockedName> entry(final String name) {
        final Optional<String> counted = new Counted(name).name();
        Optional<LockedName> found = Optional.empty();
        if (counted.isPresent()) {
            try (Connection conn = this.source.getConnection();
                PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.ENTRY)) {
                stmt.setString(1, counted.get());
                try (ResultSet res = stmt.executeQuery()) {
                    if (res.next()) {
                        found = Optional.of(DbFailedLoginStore.named(res));
                    }
                }
            } catch (final SQLException err) {
                throw new IllegalStateException(
                    "Failed to read the failed logins of a user", err
                );
            }
        }
        return found;
    }

    @Override
    public List<LockedName> locked() {
        final List<LockedName> names = new ArrayList<>(16);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.LOCKED);
            ResultSet res = stmt.executeQuery()) {
            while (res.next()) {
                names.add(DbFailedLoginStore.named(res));
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the locked users", err);
        }
        return names;
    }

    @Override
    public List<String> counted(final FailedLoginsConfig policy) {
        final List<String> names = new ArrayList<>(16);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.COUNTED)) {
            stmt.setDouble(1, (double) LoginState.countingWindow(policy).toSeconds());
            stmt.setInt(2, FailedLoginStore.MAX_COUNTED);
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    // The rule asks the user only for the start of its count,
                    // and the name for its latest failure.
                    final LoginState user = new LoginState(
                        0, null, null, 0, null,
                        DbFailedLoginStore.instant(res.getTimestamp("user_count_start"))
                    );
                    final LoginState latest = new LoginState(
                        1, res.getTimestamp("last_failure_at").toInstant(), null
                    );
                    if (latest.pending(user, res.getTimestamp("now").toInstant(), policy)) {
                        names.add(res.getString("username"));
                    }
                }
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the names with failed logins", err);
        }
        return names;
    }

    @Override
    public Purged purge(final FailedLoginsConfig policy, final int limit) {
        final int most = Math.max(limit, 0);
        return this.transaction(
            conn -> {
                final List<Purged.Ended> ended = new ArrayList<>(0);
                int removed = 0;
                if (most > 0) {
                    removed += DbFailedLoginStore.purgeAddresses(conn, policy, most, ended);
                }
                if (removed < most) {
                    removed += DbFailedLoginStore.purgeUsers(
                        conn, policy, most - removed, ended
                    );
                }
                return new Purged(removed, ended);
            },
            "Failed to remove the failed logins that no longer count"
        );
    }

    @Override
    public List<String> unlockAll() {
        final List<String> names = new ArrayList<>(16);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.LOCKED_NAMES);
            ResultSet res = stmt.executeQuery()) {
            while (res.next()) {
                names.add(res.getString(1));
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the locked users", err);
        }
        final List<String> released = new ArrayList<>(names.size());
        for (final String name : names) {
            // One name at a time, in the order of the names, each under its
            // lock: a name that was forgotten meanwhile is not named.
            final int rows = this.transaction(
                conn -> {
                    DbFailedLoginStore.lock(conn, name, FailedLoginStore.USER_WIDE);
                    try (PreparedStatement stmt =
                        conn.prepareStatement(DbFailedLoginStore.UNLOCK)) {
                        stmt.setString(1, name);
                        stmt.setString(2, name);
                        return stmt.executeUpdate();
                    }
                },
                "Failed to unlock a locked user"
            );
            if (rows > 0) {
                released.add(name);
            }
        }
        return released;
    }

    /**
     * Run work in one transaction.
     *
     * @param work The work, on the connection of the transaction
     * @param failure Message when the database fails
     * @param <T> Type of the result
     * @return What the work returned
     */
    private <T> T transaction(final Work<T> work, final String failure) {
        try (Connection conn = this.source.getConnection()) {
            final boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                final T res = work.run(conn);
                conn.commit();
                return res;
            } catch (final SQLException | RuntimeException err) {
                conn.rollback();
                throw err;
            } finally {
                conn.setAutoCommit(auto);
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(failure, err);
        }
    }

    /**
     * Create the row when it is missing, lock it and read it with the
     * database time.
     *
     * @param conn Connection of the transaction
     * @param name Counted name
     * @param address Counted address
     * @return The row
     * @throws SQLException When the database fails
     */
    private static Seen lock(
        final Connection conn, final String name, final String address
    ) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.LOCK)) {
            stmt.setString(1, name);
            stmt.setString(2, address);
            try (ResultSet res = stmt.executeQuery()) {
                if (!res.next()) {
                    throw new IllegalStateException(
                        "The row of a failed login vanished while it was counted"
                    );
                }
                return DbFailedLoginStore.seen(res, false);
            }
        }
    }

    /**
     * Write the state of the user-wide row of a name, its lock included.
     *
     * @param conn Connection of the transaction
     * @param name Counted name
     * @param after State of the row
     * @throws SQLException When the database fails
     */
    private static void writeUser(
        final Connection conn, final String name, final LoginState after
    ) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.WRITE_USER)) {
            stmt.setInt(1, after.failures());
            stmt.setTimestamp(2, DbFailedLoginStore.timestamp(after.lastFailure()));
            stmt.setTimestamp(3, DbFailedLoginStore.timestamp(after.lockedAt()));
            stmt.setInt(4, after.unconfirmed());
            stmt.setTimestamp(5, DbFailedLoginStore.timestamp(after.lastUnconfirmed()));
            stmt.setTimestamp(6, DbFailedLoginStore.timestamp(after.fullLockCountStart()));
            stmt.setString(7, name);
            stmt.executeUpdate();
        }
    }

    private static void write(
        final Connection conn, final String name, final String address,
        final LoginState after, final LoginOrigin origin
    ) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.WRITE)) {
            stmt.setInt(1, after.failures());
            stmt.setTimestamp(2, DbFailedLoginStore.timestamp(after.lastFailure()));
            stmt.setTimestamp(3, DbFailedLoginStore.timestamp(after.lockedAt()));
            stmt.setString(4, origin.clientIp());
            stmt.setString(5, origin.userAgent());
            stmt.setString(6, origin.path());
            stmt.setString(7, origin.credential());
            stmt.setString(8, name);
            stmt.setString(9, address);
            stmt.executeUpdate();
        }
    }

    /**
     * Whether a name has a row.
     *
     * @param conn Connection of the transaction
     * @param name Counted name
     * @return True when it has one
     * @throws SQLException When the database fails
     */
    private static boolean exists(final Connection conn, final String name)
        throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.EXISTS)) {
            stmt.setString(1, name);
            try (ResultSet res = stmt.executeQuery()) {
                return res.next();
            }
        }
    }

    /**
     * Remove rows of addresses that hold nothing that counts any more.
     *
     * @param conn Connection of the transaction
     * @param policy Policy in force
     * @param limit Most rows to remove
     * @param ended Where to add the ended locks removed
     * @return Rows removed
     * @throws SQLException When the database fails
     */
    private static int purgeAddresses(
        final Connection conn, final FailedLoginsConfig policy, final int limit,
        final List<Purged.Ended> ended
    ) throws SQLException {
        final List<String> names = new ArrayList<>(16);
        final List<String> addresses = new ArrayList<>(16);
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.SPENT_ADDRESSES)) {
            stmt.setDouble(1, (double) LoginState.countingWindow(policy).toSeconds());
            stmt.setBoolean(2, policy.forgetAfterMinutes() > 0);
            DbFailedLoginStore.lockEnd(stmt, 3, policy);
            stmt.setInt(5, limit);
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    if (DbFailedLoginStore.state(res)
                        .purgeable(res.getTimestamp("now").toInstant(), policy)) {
                        names.add(res.getString("username"));
                        addresses.add(res.getString("address"));
                    }
                }
            }
        }
        int removed = 0;
        if (!names.isEmpty()) {
            try (PreparedStatement stmt =
                conn.prepareStatement(DbFailedLoginStore.REMOVE_ADDRESSES)) {
                stmt.setArray(1, conn.createArrayOf("varchar", names.toArray()));
                stmt.setArray(2, conn.createArrayOf("varchar", addresses.toArray()));
                removed = DbFailedLoginStore.removed(stmt, ended);
            }
        }
        return removed;
    }

    /**
     * Remove rows of users that are left alone and hold nothing that counts
     * any more.
     *
     * @param conn Connection of the transaction
     * @param policy Policy in force
     * @param limit Most rows to remove
     * @param ended Where to add the ended locks removed
     * @return Rows removed
     * @throws SQLException When the database fails
     */
    private static int purgeUsers(
        final Connection conn, final FailedLoginsConfig policy, final int limit,
        final List<Purged.Ended> ended
    ) throws SQLException {
        final List<String> names = new ArrayList<>(16);
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.SPENT_USERS)) {
            stmt.setDouble(1, (double) LoginState.countingWindow(policy).toSeconds());
            stmt.setBoolean(2, policy.forgetAfterMinutes() > 0);
            DbFailedLoginStore.lockEnd(stmt, 3, policy);
            stmt.setDouble(5, DbFailedLoginStore.seconds(policy.secondFactorPauseMinutes()));
            stmt.setInt(6, limit);
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    if (DbFailedLoginStore.state(res)
                        .purgeable(res.getTimestamp("now").toInstant(), policy)) {
                        names.add(res.getString("username"));
                    }
                }
            }
        }
        int removed = 0;
        if (!names.isEmpty()) {
            try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.REMOVE_USERS)) {
                stmt.setArray(1, conn.createArrayOf("varchar", names.toArray()));
                removed = DbFailedLoginStore.removed(stmt, ended);
            }
        }
        return removed;
    }

    /**
     * Run a removal that hands back the rows it removed.
     *
     * @param stmt Removal, with {@code username}, {@code address} and
     *  {@code locked} returned
     * @param ended Where to add the rows that held a lock
     * @return Rows removed
     * @throws SQLException When the database fails
     */
    private static int removed(final PreparedStatement stmt, final List<Purged.Ended> ended)
        throws SQLException {
        int removed = 0;
        try (ResultSet res = stmt.executeQuery()) {
            while (res.next()) {
                removed += 1;
                if (res.getBoolean("locked")) {
                    ended.add(
                        new Purged.Ended(res.getString("username"), res.getString("address"))
                    );
                }
            }
        }
        return removed;
    }

    /**
     * Set when a lock ends by time, as {@link LoginState#lockExpired} has
     * it: whether locks end by time at all (the lock is off, or unlocks
     * automatically), and after how many seconds.
     *
     * @param stmt Statement
     * @param first Index of the first of the two parameters
     * @param policy Policy in force
     * @throws SQLException When the database fails
     */
    private static void lockEnd(
        final PreparedStatement stmt, final int first, final FailedLoginsConfig policy
    ) throws SQLException {
        final boolean off = policy.lockAfterFailures() == 0;
        stmt.setBoolean(first, off || policy.unlocksAutomatically());
        if (off) {
            stmt.setDouble(first + 1, 0.0);
        } else {
            stmt.setDouble(first + 1, DbFailedLoginStore.seconds(policy.unlockAfterMinutes()));
        }
    }

    /**
     * Minutes in seconds, as {@code make_interval(secs => ?)} takes them.
     *
     * @param minutes Minutes
     * @return Seconds
     */
    private static double seconds(final int minutes) {
        return minutes * 60.0;
    }

    /**
     * Take the lock of a name: its user-wide row, when it has one. A change
     * of one row takes it before that row; a change of a whole name creates
     * it with {@link #lock(Connection, String, String)}.
     *
     * @param conn Connection of the transaction
     * @param name Counted name
     * @throws SQLException When the database fails
     */
    private static void nameLock(final Connection conn, final String name) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.NAME_LOCK)) {
            stmt.setString(1, name);
            stmt.executeQuery().close();
        }
    }

    /**
     * Delete rows of a name and read what they held.
     *
     * @param conn Connection of the transaction
     * @param sql Delete statement returning the states
     * @param name Counted name
     * @param address Address of the row, null for the statement without one
     * @return States of the deleted rows
     * @throws SQLException When the database fails
     */
    private static List<LoginState> removed(
        final Connection conn, final String sql, final String name, final String address
    ) throws SQLException {
        final List<LoginState> gone = new ArrayList<>(4);
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, name);
            if (address != null) {
                stmt.setString(2, address);
            }
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    gone.add(DbFailedLoginStore.state(res));
                }
            }
        }
        return gone;
    }

    /**
     * Lock the user for every address when the failures came from enough
     * addresses. Called under the lock of the name, after the failure is
     * written: a failure that committed before is seen, one that commits
     * later counts for itself.
     *
     * @param conn Connection of the transaction that wrote the failure
     * @param name Counted name
     * @param address Address that failed
     * @param wide State of the user-wide row
     * @param now Time of the failure
     * @param policy Policy
     * @param origin Origin of the failure
     * @return Whether the user is locked for every address
     * @throws SQLException When the database fails
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static boolean fullLock(
        final Connection conn, final String name, final String address,
        final LoginState wide, final Instant now, final FailedLoginsConfig policy,
        final LoginOrigin origin
    ) throws SQLException {
        boolean res = wide.locked();
        if (policy.fullLockEnabled() && policy.lockAfterFailures() > 0 && !address.isEmpty()
            && (!res || wide.lockExpired(now, policy))
            && DbFailedLoginStore.addresses(conn, name, wide, now, policy)
                >= policy.fullLockAddresses()) {
            try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.FULL_LOCK)) {
                stmt.setTimestamp(1, Timestamp.from(now));
                stmt.setString(2, origin.clientIp());
                stmt.setString(3, origin.userAgent());
                stmt.setString(4, origin.path());
                stmt.setString(5, origin.credential());
                stmt.setString(6, name);
                stmt.executeUpdate();
            }
            res = true;
        }
        return res;
    }

    /**
     * Addresses with failures that count towards the full lock.
     *
     * @param conn Connection of the transaction
     * @param name Counted name
     * @param wide State of the user-wide row, with the start of the count
     * @param now Current time
     * @param policy Policy
     * @return Number of addresses, without the empty one and the user-wide row
     * @throws SQLException When the database fails
     */
    private static int addresses(
        final Connection conn, final String name, final LoginState wide, final Instant now,
        final FailedLoginsConfig policy
    ) throws SQLException {
        int res = 0;
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.ADDRESSES)) {
            stmt.setString(1, name);
            try (ResultSet rows = stmt.executeQuery()) {
                while (rows.next()) {
                    if (DbFailedLoginStore.state(rows).countsTowardsFullLock(wide, now, policy)) {
                        res += 1;
                    }
                }
            }
        }
        return res;
    }

    private static LockedName named(final ResultSet res) throws SQLException {
        final LoginState state = DbFailedLoginStore.state(res);
        return new LockedName(
            res.getString("username"), res.getString("address"),
            state.lockedAt(), state.failures(), state.lastFailure(),
            new LoginOrigin(
                res.getString("client_ip"), res.getString("user_agent"),
                res.getString("sign_in_path"), res.getString("credential")
            )
        );
    }

    private static Seen seen(final ResultSet res, final boolean full) throws SQLException {
        return new Seen(
            DbFailedLoginStore.state(res), res.getTimestamp("now").toInstant(), full
        );
    }

    private static LoginState state(final ResultSet res) throws SQLException {
        final int failures = res.getInt("failures");
        final LoginState state;
        if (res.wasNull()) {
            state = LoginState.NONE;
        } else {
            state = new LoginState(
                failures,
                DbFailedLoginStore.instant(res.getTimestamp("last_failure_at")),
                DbFailedLoginStore.instant(res.getTimestamp("locked_at")),
                res.getInt("second_factor_failures"),
                DbFailedLoginStore.instant(res.getTimestamp("last_second_factor_at")),
                DbFailedLoginStore.instant(res.getTimestamp("full_lock_count_start"))
            );
        }
        return state;
    }

    private static Instant instant(final Timestamp stamp) {
        final Instant res;
        if (stamp == null) {
            res = null;
        } else {
            res = stamp.toInstant();
        }
        return res;
    }

    private static Timestamp timestamp(final Instant instant) {
        final Timestamp res;
        if (instant == null) {
            res = null;
        } else {
            res = Timestamp.from(instant);
        }
        return res;
    }

    /**
     * Work of one transaction.
     *
     * @param <T> Type of the result
     * @since 2.2.21
     */
    @FunctionalInterface
    private interface Work<T> {
        /**
         * Run.
         *
         * @param conn Connection of the transaction
         * @return The result of the work
         * @throws SQLException When the database fails
         */
        T run(Connection conn) throws SQLException;
    }
}
