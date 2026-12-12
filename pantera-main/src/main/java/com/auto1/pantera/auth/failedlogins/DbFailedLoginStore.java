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
 * {@link FailedLoginStore#USER_WIDE} holds the user as a whole. A failure is
 * counted in one transaction that locks the row of its address and then, to
 * decide on the full lock, the user-wide row: concurrent failures, on one
 * node or on several, are each counted, and the failure that completes the
 * set of addresses sees the others. The rows are always locked in that
 * order, so transactions do not wait for each other in a circle. All times
 * are the database's ({@code clock_timestamp()}), never a node's.</p>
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
        "f.second_factor_failures, f.last_second_factor_at,",
        "COALESCE((SELECT w.locked_at IS NOT NULL FROM login_failures w",
        "WHERE w.username = ? AND w.address = '*'), FALSE) AS full_lock",
        "FROM (SELECT 1) one LEFT JOIN login_failures f ON f.username = ? AND f.address = ?"
    );

    /**
     * Makes sure a name has a row at an address.
     */
    private static final String ENSURE = String.join(
        " ",
        "INSERT INTO login_failures (username, address) VALUES (?, ?)",
        "ON CONFLICT (username, address) DO NOTHING"
    );

    /**
     * Locks the row of a name at an address and reads it with the database
     * time.
     */
    private static final String LOCK = String.join(
        " ",
        "SELECT clock_timestamp() AS now, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at",
        "FROM login_failures WHERE username = ? AND address = ? FOR UPDATE"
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
     * Counts the addresses of a name that count towards the full lock:
     * with failures that are not forgotten by time (a lock is not forgotten
     * by time), not the empty address and not the user-wide row. The time is
     * the database's.
     */
    private static final String ADDRESSES = String.join(
        " ",
        "SELECT COUNT(*) FROM login_failures",
        "WHERE username = ? AND address NOT IN ('*', '') AND failures > 0",
        "AND (locked_at IS NOT NULL OR ? = 0 OR last_failure_at IS NULL",
        "OR last_failure_at + make_interval(mins => ?) > clock_timestamp())"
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
        "second_factor_failures, last_second_factor_at"
    );

    /**
     * Removes the row of a name at an address and hands back what it held.
     */
    private static final String FORGET_ONE = String.join(
        " ",
        "DELETE FROM login_failures WHERE username = ? AND address = ?",
        "RETURNING failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at"
    );

    /**
     * Lists the locked rows.
     */
    private static final String LOCKED = String.join(
        " ",
        "SELECT username, address, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at,",
        "client_ip, user_agent, sign_in_path, credential",
        "FROM login_failures WHERE locked_at IS NOT NULL",
        "ORDER BY locked_at, username, address"
    );

    /**
     * Reads the row of one name that is locked first, else failed last.
     */
    private static final String ENTRY = String.join(
        " ",
        "SELECT username, address, failures, last_failure_at, locked_at,",
        "second_factor_failures, last_second_factor_at,",
        "client_ip, user_agent, sign_in_path, credential",
        "FROM login_failures WHERE username = ?",
        "ORDER BY (locked_at IS NULL), locked_at, last_failure_at DESC NULLS LAST, address",
        "LIMIT 1"
    );

    /**
     * Names with failed logins on record, most recent failure first.
     */
    private static final String COUNTED = String.join(
        " ",
        "SELECT username FROM login_failures WHERE failures > 0",
        "GROUP BY username ORDER BY MAX(last_failure_at) DESC NULLS LAST, username LIMIT ?"
    );

    /**
     * Removes every row of every name that has a locked row.
     */
    private static final String UNLOCK_ALL = String.join(
        " ",
        "DELETE FROM login_failures WHERE username IN",
        "(SELECT username FROM login_failures WHERE locked_at IS NOT NULL)",
        "RETURNING username"
    );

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
            stmt.setString(3, FailedLoginStore.addressOf(address));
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
    public Seen fail(
        final String name, final String address, final FailedLoginsConfig policy,
        final LoginOrigin origin
    ) {
        final Optional<String> counted = new Counted(name).name();
        final Seen res;
        if (counted.isPresent()) {
            final String key = counted.get();
            final String addr = FailedLoginStore.addressOf(address);
            res = this.transaction(
                conn -> {
                    final Seen before = DbFailedLoginStore.lock(conn, key, addr);
                    final LoginState after = before.state().failed(before.now(), policy);
                    DbFailedLoginStore.write(conn, key, addr, after, origin);
                    final boolean full;
                    if (FailedLoginStore.USER_WIDE.equals(addr)) {
                        full = after.locked();
                    } else {
                        full = DbFailedLoginStore.fullLock(conn, key, addr, policy, origin);
                    }
                    return new Seen(after, before.now(), full);
                }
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
                }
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
        final List<LoginState> gone = new ArrayList<>(4);
        if (counted.isPresent()) {
            try (Connection conn = this.source.getConnection();
                PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.FORGET)) {
                stmt.setString(1, counted.get());
                try (ResultSet res = stmt.executeQuery()) {
                    while (res.next()) {
                        gone.add(DbFailedLoginStore.state(res));
                    }
                }
            } catch (final SQLException err) {
                throw new IllegalStateException(
                    "Failed to forget the failed logins of a user", err
                );
            }
        }
        return FailedLoginStore.combined(gone);
    }

    @Override
    public LoginState forget(final String name, final String address) {
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            try (Connection conn = this.source.getConnection();
                PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.FORGET_ONE)) {
                stmt.setString(1, counted.get());
                stmt.setString(2, FailedLoginStore.addressOf(address));
                try (ResultSet res = stmt.executeQuery()) {
                    if (res.next()) {
                        state = DbFailedLoginStore.state(res);
                    }
                }
            } catch (final SQLException err) {
                throw new IllegalStateException(
                    "Failed to forget the failed logins of a user at an address", err
                );
            }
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
    public List<String> counted() {
        final List<String> names = new ArrayList<>(16);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.COUNTED)) {
            stmt.setInt(1, FailedLoginStore.MAX_COUNTED);
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    names.add(res.getString(1));
                }
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the names with failed logins", err);
        }
        return names;
    }

    @Override
    public List<String> unlockAll() {
        final Set<String> names = new LinkedHashSet<>(16);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.UNLOCK_ALL);
            ResultSet res = stmt.executeQuery()) {
            while (res.next()) {
                names.add(res.getString(1));
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to unlock the locked users", err);
        }
        return new ArrayList<>(names);
    }

    /**
     * Run work in one transaction.
     *
     * @param work The work, on the connection of the transaction
     * @return What the work returned
     */
    private Seen transaction(final Work work) {
        try (Connection conn = this.source.getConnection()) {
            final boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                final Seen res = work.run(conn);
                conn.commit();
                return res;
            } catch (final SQLException | RuntimeException err) {
                conn.rollback();
                throw err;
            } finally {
                conn.setAutoCommit(auto);
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to count a failed login", err);
        }
    }

    /**
     * Make sure the row exists, lock it and read it with the database time.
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
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.ENSURE)) {
            stmt.setString(1, name);
            stmt.setString(2, address);
            stmt.executeUpdate();
        }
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
     * Lock the user for every address when the failures came from enough
     * addresses. The user-wide row is locked first, and the addresses are
     * counted after that: a failure that committed before is seen, one that
     * commits later counts for itself.
     *
     * @param conn Connection of the transaction that wrote the failure
     * @param name Counted name
     * @param address Address that failed
     * @param policy Policy
     * @param origin Origin of the failure
     * @return Whether the user is locked for every address
     * @throws SQLException When the database fails
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static boolean fullLock(
        final Connection conn, final String name, final String address,
        final FailedLoginsConfig policy, final LoginOrigin origin
    ) throws SQLException {
        final Seen wide = DbFailedLoginStore.lock(conn, name, FailedLoginStore.USER_WIDE);
        boolean res = wide.state().locked();
        if (policy.fullLockEnabled() && !address.isEmpty()
            && (!res || wide.state().lockExpired(wide.now(), policy))
            && DbFailedLoginStore.addresses(conn, name, policy) >= policy.fullLockAddresses()) {
            try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.FULL_LOCK)) {
                stmt.setTimestamp(1, Timestamp.from(wide.now()));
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

    private static int addresses(
        final Connection conn, final String name, final FailedLoginsConfig policy
    ) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(DbFailedLoginStore.ADDRESSES)) {
            stmt.setString(1, name);
            stmt.setInt(2, policy.forgetAfterMinutes());
            stmt.setInt(3, policy.forgetAfterMinutes());
            try (ResultSet res = stmt.executeQuery()) {
                if (!res.next()) {
                    throw new IllegalStateException("The database did not count the addresses");
                }
                return res.getInt(1);
            }
        }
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
                DbFailedLoginStore.instant(res.getTimestamp("last_second_factor_at"))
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
     * @since 2.2.21
     */
    @FunctionalInterface
    private interface Work {
        /**
         * Run.
         *
         * @param conn Connection of the transaction
         * @return The state after the work
         * @throws SQLException When the database fails
         */
        Seen run(Connection conn) throws SQLException;
    }
}
