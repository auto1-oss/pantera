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
package com.auto1.pantera.db.dao;

import com.auto1.pantera.security.pgp.ArmoredKey;
import com.auto1.pantera.security.pgp.KeyringStore;
import com.auto1.pantera.security.pgp.ScopeSnapshot;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;

/**
 * The {@link ScopedKeyring} in the {@code pgp_keyring} and
 * {@code pgp_scope_marks} tables (V155), shared by every node.
 *
 * <p>Every change of the keys of a scope runs in one transaction under the
 * advisory lock of the scope ({@code pg_advisory_xact_lock(hashtext(scope))}),
 * so two nodes offering different keys for a new scope at once pin one and
 * keep the other pending: the second insert starts after the first commits and
 * sees its trusted key. Under the same lock, a stored key offered or added
 * again takes what the new copy adds (a subkey, a later expiry, a
 * revocation), so the stored copy is read and written in one transaction.</p>
 *
 * <p>Lookups read a scope at once, keys and mark, and keep that snapshot for
 * 30 seconds. The read runs outside any lock of the cache, so an invalidation
 * never waits for the database. A snapshot carries the sequence number at
 * which its read started; it is not used once its scope was changed or the
 * whole cache invalidated at a later number, so a read that was under way
 * during a change is never served after it. A change made through this
 * keyring forgets its own scope, and only when a row changed: offering a
 * stored key or marking a marked scope keeps the cache. A change made on
 * another node reaches this one through {@link #invalidate()} (cluster cache
 * invalidation) or after 30 seconds.</p>
 *
 * @since 2.2.21
 */
public final class JdbcScopedKeyring implements ScopedKeyring {

    /**
     * How long a scope read from the database is used.
     */
    private static final Duration TTL = Duration.ofSeconds(30);

    /**
     * Most scopes kept in the cache.
     */
    private static final long MAX_SCOPES = 10_000L;

    /**
     * Takes the lock of a scope until the end of the transaction.
     */
    private static final String LOCK = "SELECT pg_advisory_xact_lock(hashtext(?))";

    /**
     * Stores an offered key: trusted when the scope has no trusted key and
     * the key may sign, pending otherwise; a key the scope holds is left as
     * it is.
     */
    private static final String OFFER = String.join(
        " ",
        "INSERT INTO pgp_keyring (scope, key_id_hex, fingerprint, public_key_armored,",
        "uploaded_by, requested_for, state) VALUES (?, ?, ?, ?, 'first-use', ?,",
        "CASE WHEN CAST(? AS BOOLEAN) OR EXISTS",
        "(SELECT 1 FROM pgp_keyring WHERE scope = ? AND state = 'trusted')",
        "THEN 'pending' ELSE 'trusted' END)",
        "ON CONFLICT (scope, key_id_hex) DO NOTHING"
    );

    /**
     * Reads the state, the fingerprint and the armored copy of a key.
     */
    private static final String STORED = String.join(
        " ",
        "SELECT state, fingerprint, public_key_armored FROM pgp_keyring",
        "WHERE scope = ? AND key_id_hex = ?"
    );

    /**
     * Replaces the armored copy of a key, keeping everything else.
     */
    private static final String REFRESH = String.join(
        " ",
        "UPDATE pgp_keyring SET public_key_armored = ?",
        "WHERE scope = ? AND key_id_hex = ?"
    );

    /**
     * Stores a key an admin adds, as trusted, or with the state of its row
     * when, joined with the stored copy, it verifies nothing
     * ({@link ScopeSnapshot#added}).
     */
    private static final String ADD = String.join(
        " ",
        "INSERT INTO pgp_keyring (scope, key_id_hex, fingerprint, public_key_armored,",
        "uploaded_by, description, state) VALUES (?, ?, ?, ?, ?, ?, ?)",
        "ON CONFLICT (scope, key_id_hex) DO UPDATE SET state = EXCLUDED.state,",
        "fingerprint = EXCLUDED.fingerprint, public_key_armored = EXCLUDED.public_key_armored,",
        "uploaded_by = EXCLUDED.uploaded_by, uploaded_at = NOW(),",
        "description = EXCLUDED.description"
    );

    /**
     * Trusts a pending key.
     */
    private static final String APPROVE = String.join(
        " ",
        "UPDATE pgp_keyring SET state = 'trusted'",
        "WHERE scope = ? AND key_id_hex = ? AND state = 'pending'"
    );

    /**
     * Removes a key.
     */
    private static final String DROP =
        "DELETE FROM pgp_keyring WHERE scope = ? AND key_id_hex = ?";

    /**
     * Columns of a stored key.
     */
    private static final String COLUMNS = String.join(
        " ",
        "scope, key_id_hex, fingerprint, public_key_armored, state,",
        "requested_for, uploaded_by, uploaded_at, description"
    );

    /**
     * Reads the keys of a scope.
     */
    private static final String SCOPE_KEYS = String.join(
        " ", "SELECT", JdbcScopedKeyring.COLUMNS, "FROM pgp_keyring WHERE scope = ?"
    );

    /**
     * Reads every key.
     */
    private static final String ALL = String.join(
        " ", "SELECT", JdbcScopedKeyring.COLUMNS, "FROM pgp_keyring ORDER BY scope, key_id_hex"
    );

    /**
     * Reads the mark of a scope.
     */
    private static final String MARK = "SELECT mark FROM pgp_scope_marks WHERE scope = ?";

    /**
     * Reads every mark.
     */
    private static final String MARKS = String.join(
        " ",
        "SELECT scope, mark, requested_for, marked_by, marked_at FROM pgp_scope_marks",
        "ORDER BY scope"
    );

    /**
     * Marks a scope as waiting unless it has a mark.
     */
    private static final String WAITING = String.join(
        " ",
        "INSERT INTO pgp_scope_marks (scope, mark, requested_for)",
        "VALUES (?, 'unsigned_waiting', ?) ON CONFLICT (scope) DO NOTHING"
    );

    /**
     * Sets the mark of a scope.
     */
    private static final String SET_MARK = String.join(
        " ",
        "INSERT INTO pgp_scope_marks (scope, mark, marked_by) VALUES (?, ?, ?)",
        "ON CONFLICT (scope) DO UPDATE SET mark = EXCLUDED.mark,",
        "marked_by = EXCLUDED.marked_by, marked_at = NOW()"
    );

    /**
     * Removes the mark of a scope.
     */
    private static final String UNMARK = "DELETE FROM pgp_scope_marks WHERE scope = ?";

    /**
     * Database.
     */
    private final DataSource source;

    /**
     * Scopes read from the database, by scope.
     */
    private final Cache<String, Cached> cache;

    /**
     * Sequence of reads and invalidations.
     */
    private final AtomicLong sequence;

    /**
     * Sequence number of the last invalidation of the whole cache.
     */
    private final AtomicLong floor;

    /**
     * Sequence number of the last change of a scope made here, for scopes
     * changed since the last invalidation of the whole cache.
     */
    private final ConcurrentMap<String, Long> changed;

    /**
     * Ctor.
     *
     * @param source Database
     */
    public JdbcScopedKeyring(final DataSource source) {
        this.source = Objects.requireNonNull(source, "source");
        this.cache = Caffeine.newBuilder()
            .maximumSize(JdbcScopedKeyring.MAX_SCOPES)
            .expireAfterWrite(JdbcScopedKeyring.TTL)
            .build();
        this.sequence = new AtomicLong();
        this.floor = new AtomicLong();
        this.changed = new ConcurrentHashMap<>();
    }

    @Override
    public KeyringStore trusted(final String scope) {
        final String name = ScopedKeyring.scope(scope);
        return ScopeSnapshot.store(() -> this.view(name));
    }

    @Override
    public List<ScopedKey> trustedKeys(final String scope) {
        return this.view(ScopedKeyring.scope(scope)).trustedKeys();
    }

    @Override
    public Trust trust(final String scope, final long keyId) {
        return this.view(ScopedKeyring.scope(scope)).trust(keyId);
    }

    @Override
    public Trust offer(final String scope, final byte[] armored, final String requestedFor) {
        final String name = ScopedKeyring.scope(scope);
        final ArmoredKey key = ArmoredKey.parse(armored);
        final Offered res = this.transaction(
            name,
            conn -> {
                final Stored stored = JdbcScopedKeyring.stored(conn, name, key.keyIdHex());
                final Offered out;
                if (stored == null) {
                    out = JdbcScopedKeyring.insert(conn, name, key, requestedFor);
                } else if (key.fingerprint().equalsIgnoreCase(stored.fingerprint())) {
                    final Optional<ArmoredKey> fresh = ScopeSnapshot.refresh(name, key, stored.armored());
                    if (fresh.isPresent()) {
                        try (PreparedStatement stmt =
                            conn.prepareStatement(JdbcScopedKeyring.REFRESH)) {
                            stmt.setString(1, fresh.get().armored());
                            stmt.setString(2, name);
                            stmt.setString(3, key.keyIdHex());
                            stmt.executeUpdate();
                        }
                    }
                    final List<ScopedKey> rows;
                    if (fresh.isPresent()) {
                        rows = JdbcScopedKeyring.scoped(conn, name, fresh.get());
                    } else {
                        rows = List.of();
                    }
                    out = new Offered(
                        fresh.isPresent(),
                        ScopeSnapshot.offered(name, stored.state(), stored.fingerprint(), key),
                        stored.state(), fresh.orElse(null), false, rows
                    );
                } else {
                    out = new Offered(
                        false,
                        ScopeSnapshot.offered(name, stored.state(), stored.fingerprint(), key),
                        stored.state(), null, false, List.of()
                    );
                }
                return out;
            },
            "Failed to offer a PGP key"
        );
        if (res.changed()) {
            this.changed(name);
        }
        if (res.unusable()) {
            ScopeSnapshot.unusable(name, key, requestedFor);
        }
        if (res.refreshed() != null) {
            ScopeSnapshot.refreshed(name, res.refreshed(), res.state(), res.rows());
            ScopeSnapshot.revocations(name, res.refreshed(), res.rows());
        } else if (res.changed()) {
            ScopeSnapshot.revocations(name, key, res.rows());
        }
        return res.trust();
    }

    @Override
    public Mark mark(final String scope) {
        return this.view(ScopedKeyring.scope(scope)).mark();
    }

    @Override
    public void unsignedWaiting(final String scope, final String requestedFor) {
        final String name = ScopedKeyring.scope(scope);
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.WAITING)) {
            stmt.setString(1, name);
            stmt.setString(2, requestedFor);
            if (stmt.executeUpdate() > 0) {
                this.changed(name);
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to mark a PGP key scope as waiting", err);
        }
    }

    @Override
    public List<ScopedKey> all() {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.ALL);
            ResultSet rows = stmt.executeQuery()) {
            return JdbcScopedKeyring.keys(rows);
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the PGP keys", err);
        }
    }

    @Override
    public List<ScopeMark> marks() {
        try (Connection conn = this.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.MARKS);
            ResultSet rows = stmt.executeQuery()) {
            final List<ScopeMark> marks = new ArrayList<>();
            while (rows.next()) {
                final Mark mark = JdbcScopedKeyring.markOf(rows.getString("mark"));
                if (mark != Mark.NONE) {
                    marks.add(
                        new ScopeMark(
                            rows.getString("scope"), mark, rows.getString("requested_for"),
                            rows.getString("marked_by"),
                            rows.getTimestamp("marked_at").toInstant()
                        )
                    );
                }
            }
            return marks;
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to list the marks of the PGP key scopes", err);
        }
    }

    @Override
    public void add(
        final String scope, final byte[] armored, final String description, final String actor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final ArmoredKey offered = ArmoredKey.parse(armored);
        final Added res = this.transaction(
            name,
            conn -> {
                final Stored stored = JdbcScopedKeyring.stored(conn, name, offered.keyIdHex());
                final ArmoredKey key;
                final List<ScopedKey> held;
                final String state;
                if (stored == null) {
                    key = offered;
                    held = JdbcScopedKeyring.scoped(conn, name, key);
                    state = ScopeSnapshot.TRUSTED;
                } else {
                    key = offered.over(stored.fingerprint(), stored.armored());
                    held = JdbcScopedKeyring.scoped(conn, name, key);
                    state = ScopeSnapshot.added(stored.state(), stored.fingerprint(), key, held);
                }
                final List<String> old;
                if (ScopeSnapshot.retires(key, held)) {
                    final List<ScopedKey> all = JdbcScopedKeyring.rows(conn, name);
                    old = ScopeSnapshot.retired(all, key);
                    if (!old.isEmpty()) {
                        final List<String> wider = ScopeSnapshot.widened(
                            all,
                            new ScopedKey(
                                name, key.keyIdHex(), key.fingerprint(), key.armored(), state,
                                null, actor, Instant.now(), description
                            ),
                            old
                        );
                        if (!wider.isEmpty()) {
                            throw new ScopedKeyring.Widening(name, key.keyIdHex(), old, wider);
                        }
                    }
                    try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.DROP)) {
                        for (final String row : old) {
                            stmt.setString(1, name);
                            stmt.setString(2, row);
                            stmt.executeUpdate();
                        }
                    }
                } else {
                    old = List.of();
                }
                final int rows;
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.ADD)) {
                    stmt.setString(1, name);
                    stmt.setString(2, key.keyIdHex());
                    stmt.setString(3, key.fingerprint());
                    stmt.setString(4, key.armored());
                    stmt.setString(5, actor);
                    stmt.setString(6, description);
                    stmt.setString(7, state);
                    rows = stmt.executeUpdate();
                }
                return new Added(rows > 0 || !old.isEmpty(), key, held, old);
            },
            "Failed to add a PGP key"
        );
        if (res.changed()) {
            this.changed(name);
            ScopeSnapshot.retiredRows(name, res.key().keyIdHex(), res.old(), actor);
            ScopeSnapshot.revocations(name, res.key(), res.rows());
        }
    }

    @Override
    public boolean approve(final String scope, final String keyIdHex, final String actor) {
        return this.change(scope, keyIdHex, JdbcScopedKeyring.APPROVE, "Failed to approve a PGP key");
    }

    @Override
    public Dropped drop(
        final String scope, final String keyIdHex, final boolean keepTrusted, final String actor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final String id = ScopedKeyring.keyIdHex(keyIdHex);
        final Dropped res = this.transaction(
            name,
            conn -> {
                final List<ScopedKey> stored;
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.SCOPE_KEYS)) {
                    stmt.setString(1, name);
                    try (ResultSet rows = stmt.executeQuery()) {
                        stored = JdbcScopedKeyring.keys(rows);
                    }
                }
                final List<String> gone = ScopeSnapshot.dropped(stored, id);
                if (keepTrusted && ScopeSnapshot.lastTrusted(stored, gone)) {
                    return Dropped.refused();
                }
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.DROP)) {
                    for (final String row : gone) {
                        stmt.setString(1, name);
                        stmt.setString(2, row);
                        stmt.executeUpdate();
                    }
                }
                return gone.isEmpty() ? Dropped.none() : Dropped.rows(gone);
            },
            "Failed to drop a PGP key"
        );
        if (!res.removed().isEmpty()) {
            this.changed(name);
            ScopeSnapshot.droppedRows(name, id, res.removed());
        }
        return res;
    }

    @Override
    public void setMark(final String scope, final Mark mark, final String actor) {
        final String name = ScopedKeyring.scope(scope);
        final int rows;
        try (Connection conn = this.source.getConnection()) {
            if (mark == Mark.NONE) {
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.UNMARK)) {
                    stmt.setString(1, name);
                    rows = stmt.executeUpdate();
                }
            } else {
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.SET_MARK)) {
                    stmt.setString(1, name);
                    stmt.setString(2, mark.name().toLowerCase(Locale.ROOT));
                    stmt.setString(3, actor);
                    rows = stmt.executeUpdate();
                }
            }
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to set the mark of a PGP key scope", err);
        }
        if (rows > 0) {
            this.changed(name);
        }
    }

    @Override
    public void invalidate() {
        final long now = this.sequence.incrementAndGet();
        this.floor.accumulateAndGet(now, Math::max);
        this.changed.values().removeIf(at -> at <= now);
        this.cache.invalidateAll();
    }

    /**
     * What a scope holds: from the cache when it was read after the last
     * change of the scope and the last invalidation, else from the database.
     * The database is read outside any lock of the cache; a failed read is
     * not cached.
     *
     * @param scope Scope, in lower case
     * @return Snapshot of the scope
     */
    private ScopeSnapshot view(final String scope) {
        final Cached hit = this.cache.getIfPresent(scope);
        final ScopeSnapshot res;
        if (hit != null && this.current(scope, hit.start())) {
            res = hit.snapshot();
        } else {
            final long start = this.sequence.get();
            res = this.load(scope);
            this.cache.asMap().merge(
                scope, new Cached(start, res),
                (old, fresh) -> {
                    final Cached kept;
                    if (old.start() >= fresh.start()) {
                        kept = old;
                    } else {
                        kept = fresh;
                    }
                    return kept;
                }
            );
        }
        return res;
    }

    /**
     * Whether a read that started at a sequence number shows the scope as it
     * is: no change of the scope and no invalidation came after it started.
     *
     * @param scope Scope, in lower case
     * @param start Sequence number at which the read started
     * @return Whether the read is current
     */
    private boolean current(final String scope, final long start) {
        return start >= this.floor.get() && start >= this.changed.getOrDefault(scope, 0L);
    }

    /**
     * Forget a scope this keyring changed. Called after the change is
     * committed, so a read that starts afterwards sees it.
     *
     * @param scope Scope, in lower case
     */
    private void changed(final String scope) {
        this.changed.merge(scope, this.sequence.incrementAndGet(), Math::max);
        this.cache.invalidate(scope);
    }

    /**
     * Read a scope from the database.
     *
     * @param scope Scope, in lower case
     * @return Snapshot of the scope
     */
    private ScopeSnapshot load(final String scope) {
        try (Connection conn = this.source.getConnection()) {
            final List<ScopedKey> rows;
            try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.SCOPE_KEYS)) {
                stmt.setString(1, scope);
                try (ResultSet res = stmt.executeQuery()) {
                    rows = JdbcScopedKeyring.keys(res);
                }
            }
            Mark mark = Mark.NONE;
            try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.MARK)) {
                stmt.setString(1, scope);
                try (ResultSet res = stmt.executeQuery()) {
                    if (res.next()) {
                        mark = JdbcScopedKeyring.markOf(res.getString(1));
                    }
                }
            }
            return new ScopeSnapshot(rows, mark);
        } catch (final SQLException err) {
            throw new IllegalStateException("Failed to read the PGP keys of scope " + scope, err);
        }
    }

    /**
     * A stored key, read in a transaction that holds the lock of its scope.
     *
     * @param conn Connection of the transaction
     * @param scope Scope, in lower case
     * @param id Id of the primary key
     * @return The stored key, or null when the scope does not hold it
     * @throws SQLException On a database failure
     */
    private static Stored stored(final Connection conn, final String scope, final String id)
        throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.STORED)) {
            stmt.setString(1, scope);
            stmt.setString(2, id);
            try (ResultSet rows = stmt.executeQuery()) {
                Stored res = null;
                if (rows.next()) {
                    res = new Stored(
                        rows.getString("state"), rows.getString("fingerprint"),
                        rows.getString("public_key_armored")
                    );
                }
                return res;
            }
        }
    }

    /**
     * Store an offered key the scope does not hold: pinned when the scope has
     * no trusted key and the key may sign, pending otherwise.
     *
     * @param conn Connection of the transaction
     * @param scope Scope, in lower case
     * @param key The offered key
     * @param requestedFor What asked for the key
     * @return What the offer came to
     * @throws SQLException On a database failure
     */
    private static Offered insert(
        final Connection conn, final String scope, final ArmoredKey key, final String requestedFor
    ) throws SQLException {
        final List<ScopedKey> rows = JdbcScopedKeyring.scoped(conn, scope, key);
        final boolean usable = ScopeSnapshot.usable(key, rows);
        final boolean inserted;
        try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.OFFER)) {
            stmt.setString(1, scope);
            stmt.setString(2, key.keyIdHex());
            stmt.setString(3, key.fingerprint());
            stmt.setString(4, key.armored());
            stmt.setString(5, requestedFor);
            stmt.setBoolean(6, !usable);
            stmt.setString(7, scope);
            inserted = stmt.executeUpdate() > 0;
        }
        final Stored stored = JdbcScopedKeyring.stored(conn, scope, key.keyIdHex());
        if (stored == null) {
            throw new IllegalStateException("The offered key vanished from scope " + scope);
        }
        return new Offered(
            inserted,
            ScopeSnapshot.offered(scope, stored.state(), stored.fingerprint(), key),
            stored.state(), null, inserted && !usable, rows
        );
    }

    /**
     * The stored keys of a scope a key's designated revokers may be among
     * ({@link ScopeSnapshot#usable(ArmoredKey, List)}), read in a transaction
     * that holds the lock of the scope: only when the key carries a key
     * revocation by a designated revoker.
     *
     * @param conn Connection of the transaction
     * @param scope Scope, in lower case
     * @param key The key
     * @return Every stored key of the scope; none when the key carries no
     *  such revocation
     * @throws SQLException On a database failure
     */
    private static List<ScopedKey> scoped(
        final Connection conn, final String scope, final ArmoredKey key
    ) throws SQLException {
        final List<ScopedKey> res;
        if (key.designatedRevocation()) {
            res = JdbcScopedKeyring.rows(conn, scope);
        } else {
            res = List.of();
        }
        return res;
    }

    /**
     * Every stored key of a scope, read in a transaction.
     *
     * @param conn Connection of the transaction
     * @param scope Scope
     * @return Stored keys of the scope
     * @throws SQLException On a database failure
     */
    private static List<ScopedKey> rows(final Connection conn, final String scope)
        throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.SCOPE_KEYS)) {
            stmt.setString(1, scope);
            try (ResultSet rows = stmt.executeQuery()) {
                return JdbcScopedKeyring.keys(rows);
            }
        }
    }

    /**
     * Approve a key under the lock of its scope.
     *
     * @param scope Scope
     * @param keyIdHex Id of the primary key
     * @param sql Statement with the scope and the key id as parameters
     * @param failure Message of a failure
     * @return Whether a row changed
     */
    private boolean change(
        final String scope, final String keyIdHex, final String sql, final String failure
    ) {
        final String name = ScopedKeyring.scope(scope);
        final String id = ScopedKeyring.keyIdHex(keyIdHex);
        final boolean res = this.transaction(
            name,
            conn -> {
                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    stmt.setString(1, name);
                    stmt.setString(2, id);
                    return stmt.executeUpdate();
                }
            },
            failure
        ) > 0;
        if (res) {
            this.changed(name);
        }
        return res;
    }

    /**
     * Run work in one transaction under the lock of a scope.
     *
     * @param scope Scope, in lower case
     * @param work Work
     * @param failure Message of a failure
     * @param <T> Result type
     * @return Result of the work
     */
    private <T> T transaction(final String scope, final Work<T> work, final String failure) {
        try (Connection conn = this.source.getConnection()) {
            final boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement stmt = conn.prepareStatement(JdbcScopedKeyring.LOCK)) {
                    stmt.setString(1, scope);
                    stmt.execute();
                }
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
     * Stored keys of a result.
     *
     * @param rows Result with {@link #COLUMNS}
     * @return Keys
     * @throws SQLException On a database failure
     */
    private static List<ScopedKey> keys(final ResultSet rows) throws SQLException {
        final List<ScopedKey> keys = new ArrayList<>();
        while (rows.next()) {
            keys.add(
                new ScopedKey(
                    rows.getString("scope"),
                    rows.getString("key_id_hex"),
                    rows.getString("fingerprint"),
                    rows.getString("public_key_armored"),
                    rows.getString("state"),
                    rows.getString("requested_for"),
                    rows.getString("uploaded_by"),
                    rows.getTimestamp("uploaded_at").toInstant(),
                    rows.getString("description")
                )
            );
        }
        return keys;
    }

    /**
     * Mark of a stored value. A value this version does not know expects a
     * signature.
     *
     * @param value Stored mark
     * @return Mark
     */
    private static Mark markOf(final String value) {
        final Mark res;
        if ("unsigned_allowed".equals(value)) {
            res = Mark.UNSIGNED_ALLOWED;
        } else if ("unsigned_waiting".equals(value)) {
            res = Mark.UNSIGNED_WAITING;
        } else {
            res = Mark.NONE;
        }
        return res;
    }

    /**
     * A scope read from the database.
     *
     * @param start Sequence number at which the read started
     * @param snapshot What the scope held
     */
    private record Cached(long start, ScopeSnapshot snapshot) {
    }

    /**
     * What an offer came to.
     *
     * @param changed Whether the offer stored or changed a row
     * @param trust Trust of the offered key
     * @param state State of the stored key
     * @param refreshed The stored key when the offer refreshed it, else null
     * @param unusable Whether the offer stored a key that may not sign
     * @param rows Stored keys of the scope, read when the key stored carries
     *  a key revocation by a designated revoker
     */
    private record Offered(
        boolean changed, Trust trust, String state, ArmoredKey refreshed, boolean unusable,
        List<ScopedKey> rows
    ) {
    }

    /**
     * What an add came to.
     *
     * @param changed Whether the add stored, changed or dropped a row
     * @param key The key as stored
     * @param rows Stored keys of the scope, read when the key carries a key
     *  revocation by a designated revoker
     * @param old Ids of the old rows of the key, or of its revoked subkeys,
     *  dropped with it ({@link ScopeSnapshot#retired})
     */
    private record Added(
        boolean changed, ArmoredKey key, List<ScopedKey> rows, List<String> old
    ) {
    }

    /**
     * A stored key, as an offer or an add reads it.
     *
     * @param state State
     * @param fingerprint Fingerprint of the primary key
     * @param armored ASCII-armored copy
     */
    private record Stored(String state, String fingerprint, String armored) {
    }

    /**
     * Work in a transaction.
     *
     * @param <T> Result type
     */
    @FunctionalInterface
    private interface Work<T> {
        /**
         * Run.
         *
         * @param conn Connection of the transaction
         * @return Result
         * @throws SQLException On a database failure
         */
        T run(Connection conn) throws SQLException;
    }
}
