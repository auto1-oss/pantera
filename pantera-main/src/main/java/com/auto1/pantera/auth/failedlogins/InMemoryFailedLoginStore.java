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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Failed logins kept in the memory of this process: for an installation
 * without a database. The counts are per node and do not survive a restart.
 *
 * @since 2.2.15
 */
public final class InMemoryFailedLoginStore implements FailedLoginStore {

    /**
     * Rows of the counted names, by name and then by address. Every access
     * holds {@link #lock}: a failure changes an address and the user-wide
     * row together.
     */
    private final Map<String, Map<String, Entry>> entries;

    /**
     * Guards {@link #entries}.
     */
    private final Object lock;

    /**
     * Clock.
     */
    private final Supplier<Instant> clock;

    /**
     * Ctor with the system clock.
     */
    public InMemoryFailedLoginStore() {
        this(Instant::now);
    }

    /**
     * Ctor.
     *
     * @param clock Clock
     */
    public InMemoryFailedLoginStore(final Supplier<Instant> clock) {
        this.entries = new HashMap<>();
        this.lock = new Object();
        this.clock = clock;
    }

    @Override
    public Seen read(final String name, final String address) {
        final String addr = FailedLoginStore.rowOf(address);
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        boolean full = false;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                state = this.row(counted.get(), addr).map(Entry::state).orElse(LoginState.NONE);
                full = this.row(counted.get(), FailedLoginStore.USER_WIDE)
                    .map(held -> held.state().locked()).orElse(false);
            }
        }
        return new Seen(state, this.clock.get(), full);
    }

    @Override
    public LoginState total(final String name) {
        final Optional<String> counted = new Counted(name).name();
        final List<LoginState> rows = new ArrayList<>(4);
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> held = this.entries.get(counted.get());
                if (held != null) {
                    for (final Entry row : held.values()) {
                        rows.add(row.state());
                    }
                }
            }
        }
        return FailedLoginStore.combined(rows);
    }

    @Override
    public Seen fail(
        final String name, final String address, final FailedLoginsConfig policy,
        final LoginOrigin origin
    ) {
        final Instant now = this.clock.get();
        final String addr = FailedLoginStore.rowOf(address);
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        boolean full = false;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows =
                    this.entries.computeIfAbsent(counted.get(), key -> new HashMap<>());
                final LoginState before =
                    Optional.ofNullable(rows.get(addr)).map(Entry::state).orElse(LoginState.NONE);
                // The row of the user is there for every name that has a row,
                // as in the database, where it is the lock of the name.
                rows.putIfAbsent(
                    FailedLoginStore.USER_WIDE, new Entry(LoginState.NONE, LoginOrigin.UNKNOWN)
                );
                state = before.failed(now, policy);
                rows.put(addr, new Entry(state, origin));
                if (FailedLoginStore.USER_WIDE.equals(addr)) {
                    full = state.locked();
                } else {
                    full = this.fullLock(rows, addr, now, policy, origin);
                }
            }
        }
        return new Seen(state, now, full);
    }

    @Override
    public Seen unconfirmed(final String name, final FailedLoginsConfig policy) {
        final Instant now = this.clock.get();
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows =
                    this.entries.computeIfAbsent(counted.get(), key -> new HashMap<>());
                final Entry held = rows.get(FailedLoginStore.USER_WIDE);
                final Entry res;
                if (held == null) {
                    res = new Entry(
                        LoginState.NONE.unconfirmed(now, policy), LoginOrigin.UNKNOWN
                    );
                } else {
                    res = new Entry(held.state().unconfirmed(now, policy), held.origin());
                }
                rows.put(FailedLoginStore.USER_WIDE, res);
                state = res.state();
            }
        }
        return new Seen(state, now, state.locked());
    }

    @Override
    public LoginState forget(final String name) {
        final Optional<String> counted = new Counted(name).name();
        final List<LoginState> gone = new ArrayList<>(4);
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows = this.entries.remove(counted.get());
                if (rows != null) {
                    for (final Entry row : rows.values()) {
                        gone.add(row.state());
                    }
                }
            }
        }
        return FailedLoginStore.combined(gone);
    }

    @Override
    public LoginState forget(final String name, final String address) {
        final String addr = FailedLoginStore.rowOf(address);
        FailedLoginStore.notUserWide(addr);
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows = this.entries.get(counted.get());
                if (rows != null) {
                    final Entry gone = rows.remove(addr);
                    if (gone != null) {
                        state = gone.state();
                    }
                    if (rows.isEmpty()) {
                        this.entries.remove(counted.get());
                    }
                }
            }
        }
        return state;
    }

    @Override
    public Seen succeeded(final String name, final String address) {
        final Instant now = this.clock.get();
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows =
                    this.entries.computeIfAbsent(counted.get(), key -> new HashMap<>());
                rows.remove(FailedLoginStore.addressOf(address));
                final Entry held = rows.getOrDefault(
                    FailedLoginStore.USER_WIDE, new Entry(LoginState.NONE, LoginOrigin.UNKNOWN)
                );
                state = held.state().succeeded(now);
                rows.put(FailedLoginStore.USER_WIDE, new Entry(state, held.origin()));
            }
        }
        return new Seen(state, now, state.locked());
    }

    @Override
    public LoginState unlockFullLock(final String name) {
        final Instant now = this.clock.get();
        final Optional<String> counted = new Counted(name).name();
        LoginState state = LoginState.NONE;
        if (counted.isPresent()) {
            synchronized (this.lock) {
                // A name without rows gets none.
                final Map<String, Entry> rows = this.entries.get(counted.get());
                if (rows != null && !rows.isEmpty()) {
                    final Entry held = rows.getOrDefault(
                        FailedLoginStore.USER_WIDE,
                        new Entry(LoginState.NONE, LoginOrigin.UNKNOWN)
                    );
                    rows.put(
                        FailedLoginStore.USER_WIDE,
                        new Entry(held.state().restarted(now), held.origin())
                    );
                    state = held.state();
                }
            }
        }
        return state;
    }

    @Override
    public Optional<LockedName> entry(final String name) {
        final Optional<String> counted = new Counted(name).name();
        Optional<LockedName> res = Optional.empty();
        if (counted.isPresent()) {
            synchronized (this.lock) {
                final Map<String, Entry> rows = this.entries.get(counted.get());
                if (rows != null) {
                    res = rows.entrySet().stream()
                        .filter(InMemoryFailedLoginStore::holdsSomething)
                        .map(one -> InMemoryFailedLoginStore.named(counted.get(), one))
                        .min(
                            Comparator.comparing(
                                (LockedName one) -> one.lockedAt() == null
                            ).thenComparing(
                                LockedName::lockedAt,
                                Comparator.nullsLast(Comparator.naturalOrder())
                            ).thenComparing(
                                LockedName::lastFailure,
                                Comparator.nullsLast(Comparator.reverseOrder())
                            ).thenComparing(LockedName::address)
                        );
                }
            }
        }
        return res;
    }

    @Override
    public List<LockedName> locked() {
        final List<LockedName> res = new ArrayList<>(16);
        synchronized (this.lock) {
            for (final Map.Entry<String, Map<String, Entry>> name : this.entries.entrySet()) {
                for (final Map.Entry<String, Entry> row : name.getValue().entrySet()) {
                    if (row.getValue().state().locked()) {
                        res.add(InMemoryFailedLoginStore.named(name.getKey(), row));
                    }
                }
            }
        }
        res.sort(
            Comparator.comparing(LockedName::lockedAt).thenComparing(LockedName::name)
                .thenComparing(LockedName::address)
        );
        return res;
    }

    @Override
    public List<String> counted(final FailedLoginsConfig policy) {
        final Instant now = this.clock.get();
        final Map<String, Instant> last = new HashMap<>(16);
        synchronized (this.lock) {
            for (final Map.Entry<String, Map<String, Entry>> name : this.entries.entrySet()) {
                final LoginState user = Optional.ofNullable(
                    name.getValue().get(FailedLoginStore.USER_WIDE)
                ).map(Entry::state).orElse(LoginState.NONE);
                for (final Entry row : name.getValue().values()) {
                    if (row.state().pending(user, now, policy)) {
                        last.merge(
                            name.getKey(), row.state().lastFailure(),
                            (one, two) -> {
                                final Instant res;
                                if (one.isAfter(two)) {
                                    res = one;
                                } else {
                                    res = two;
                                }
                                return res;
                            }
                        );
                    }
                }
            }
        }
        final List<String> names = new ArrayList<>(last.keySet());
        names.sort(
            Comparator.comparing((String one) -> last.get(one)).reversed()
                .thenComparing(Comparator.naturalOrder())
        );
        return new ArrayList<>(
            names.subList(0, Math.min(names.size(), FailedLoginStore.MAX_COUNTED))
        );
    }

    @Override
    public Purged purge(final FailedLoginsConfig policy, final int limit) {
        final Instant now = this.clock.get();
        final List<Purged.Ended> ended = new ArrayList<>(0);
        int removed = 0;
        synchronized (this.lock) {
            // Rows of addresses with failures first, the oldest failure first.
            final List<Spent> spent = new ArrayList<>(16);
            for (final Map.Entry<String, Map<String, Entry>> name : this.entries.entrySet()) {
                for (final Map.Entry<String, Entry> row : name.getValue().entrySet()) {
                    final LoginState state = row.getValue().state();
                    if (!FailedLoginStore.USER_WIDE.equals(row.getKey()) && state.failures() > 0
                        && state.purgeable(now, policy)) {
                        spent.add(new Spent(name.getKey(), row.getKey(), state));
                    }
                }
            }
            spent.sort(
                Comparator.comparing(
                    row -> row.state().lastFailure(),
                    Comparator.nullsFirst(Comparator.<Instant>naturalOrder())
                )
            );
            final int most = Math.min(spent.size(), Math.max(limit, 0));
            for (final Spent row : spent.subList(0, most)) {
                final Map<String, Entry> rows = this.entries.get(row.name());
                rows.remove(row.address());
                if (rows.isEmpty()) {
                    this.entries.remove(row.name());
                }
                if (row.state().locked()) {
                    ended.add(new Purged.Ended(row.name(), row.address()));
                }
                removed += 1;
            }
            // Then the row of a user that is left alone and holds nothing.
            final List<Spent> alone = new ArrayList<>(16);
            for (final Map.Entry<String, Map<String, Entry>> name : this.entries.entrySet()) {
                final Entry wide = name.getValue().get(FailedLoginStore.USER_WIDE);
                if (name.getValue().size() == 1 && wide != null
                    && wide.state().purgeable(now, policy)) {
                    alone.add(new Spent(name.getKey(), FailedLoginStore.USER_WIDE, wide.state()));
                }
            }
            alone.sort(Comparator.comparing(Spent::name));
            final int room = Math.min(alone.size(), Math.max(limit - removed, 0));
            for (final Spent row : alone.subList(0, room)) {
                this.entries.remove(row.name());
                if (row.state().locked()) {
                    ended.add(new Purged.Ended(row.name(), row.address()));
                }
                removed += 1;
            }
        }
        return new Purged(removed, ended);
    }

    @Override
    public List<String> unlockAll() {
        final List<String> res = new ArrayList<>(16);
        synchronized (this.lock) {
            final Set<String> names = new HashSet<>(16);
            for (final LockedName one : this.locked()) {
                names.add(one.name());
            }
            for (final String name : names) {
                this.entries.remove(name);
                res.add(name);
            }
        }
        res.sort(Comparator.naturalOrder());
        return res;
    }

    /**
     * One row.
     *
     * @param name Counted name
     * @param address Counted address
     * @return The row, if there is one
     */
    private Optional<Entry> row(final String name, final String address) {
        return Optional.ofNullable(this.entries.get(name)).map(rows -> rows.get(address));
    }

    /**
     * Lock the user for every address when the failures came from enough
     * addresses. Called with the lock held, after the address row is written
     * and the row of the user is there.
     *
     * @param rows Rows of the name
     * @param address Address that failed
     * @param now Time of the failure
     * @param policy Policy
     * @param origin Origin of the failure
     * @return Whether the user is locked for every address
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private boolean fullLock(
        final Map<String, Entry> rows, final String address, final Instant now,
        final FailedLoginsConfig policy, final LoginOrigin origin
    ) {
        final Entry wide = rows.get(FailedLoginStore.USER_WIDE);
        boolean res = wide.state().locked();
        if (policy.fullLockEnabled() && policy.lockAfterFailures() > 0 && !address.isEmpty()
            && (!res || wide.state().lockExpired(now, policy))
            && InMemoryFailedLoginStore.addresses(rows, wide.state(), now, policy)
                >= policy.fullLockAddresses()) {
            final LoginState base = wide.state();
            rows.put(
                FailedLoginStore.USER_WIDE,
                new Entry(
                    new LoginState(
                        base.failures(), base.lastFailure(), now,
                        base.unconfirmed(), base.lastUnconfirmed(), base.fullLockCountStart()
                    ),
                    origin
                )
            );
            res = true;
        }
        return res;
    }

    /**
     * Addresses with failures that count towards the full lock.
     *
     * @param rows Rows of the name
     * @param wide State of the user-wide row, with the start of the count
     * @param now Current time
     * @param policy Policy
     * @return Number of addresses, without the empty one and the user-wide row
     */
    private static int addresses(
        final Map<String, Entry> rows, final LoginState wide, final Instant now,
        final FailedLoginsConfig policy
    ) {
        int res = 0;
        for (final Map.Entry<String, Entry> row : rows.entrySet()) {
            final LoginState state = row.getValue().state();
            if (!row.getKey().isEmpty() && !FailedLoginStore.USER_WIDE.equals(row.getKey())
                && state.countsTowardsFullLock(wide, now, policy)) {
                res += 1;
            }
        }
        return res;
    }

    /**
     * Whether a row is an entry of its name: any row of an address, and the
     * row of the user while it has failures or a lock (not one that holds
     * only the start of the count or second factors).
     *
     * @param row Row with its address
     * @return True when it is
     */
    private static boolean holdsSomething(final Map.Entry<String, Entry> row) {
        final LoginState state = row.getValue().state();
        return !FailedLoginStore.USER_WIDE.equals(row.getKey())
            || state.failures() > 0 || state.locked();
    }

    private static LockedName named(final String name, final Map.Entry<String, Entry> row) {
        final LoginState state = row.getValue().state();
        return new LockedName(
            name, row.getKey(), state.lockedAt(), state.failures(), state.lastFailure(),
            row.getValue().origin()
        );
    }

    /**
     * State of a row with the origin of its last failure.
     *
     * @param state State
     * @param origin Origin of the last failed login
     * @since 2.2.15
     */
    private record Entry(LoginState state, LoginOrigin origin) {
    }

    /**
     * A row that holds nothing that counts any more.
     *
     * @param name Counted name
     * @param address Counted address
     * @param state What it holds
     * @since 2.2.21
     */
    private record Spent(String name, String address, LoginState state) {
    }
}
