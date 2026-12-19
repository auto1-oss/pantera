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
package com.auto1.pantera.security.pgp;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * A {@link ScopedKeyring} in memory, for tests and for an installation
 * without a database: what it pins is forgotten when the process stops.
 * Every method takes the lock of the keyring, so a first use is decided once.
 *
 * @since 2.2.21
 */
public final class InMemoryScopedKeyring implements ScopedKeyring {

    /**
     * Uploader of a key pinned on first use.
     */
    private static final String FIRST_USE = "first-use";

    /**
     * Stored keys by scope, then by primary key id.
     */
    private final Map<String, Map<String, ScopedKey>> keys = new HashMap<>();

    /**
     * Marks by scope.
     */
    private final Map<String, ScopeMark> marks = new TreeMap<>();

    /**
     * Snapshots of scopes read since the last change.
     */
    private final Map<String, ScopeSnapshot> views = new HashMap<>();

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
    public synchronized Trust offer(
        final String scope, final byte[] armored, final String requestedFor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final ArmoredKey key = ArmoredKey.parse(armored);
        final Map<String, ScopedKey> scoped = this.keys.computeIfAbsent(name, any -> new TreeMap<>());
        ScopedKey stored = scoped.get(key.keyIdHex());
        if (stored == null) {
            final boolean usable = ScopeSnapshot.usable(key, new ArrayList<>(scoped.values()));
            final boolean pinned = scoped.values().stream()
                .anyMatch(row -> ScopeSnapshot.TRUSTED.equals(row.state()));
            final String state;
            if (pinned || !usable) {
                state = ScopeSnapshot.PENDING;
            } else {
                state = ScopeSnapshot.TRUSTED;
            }
            stored = new ScopedKey(
                name, key.keyIdHex(), key.fingerprint(), key.armored(), state,
                requestedFor, InMemoryScopedKeyring.FIRST_USE, Instant.now(), null
            );
            scoped.put(key.keyIdHex(), stored);
            this.views.remove(name);
            if (!usable) {
                ScopeSnapshot.unusable(name, key, requestedFor);
            }
            ScopeSnapshot.revocations(name, key, new ArrayList<>(scoped.values()));
        } else if (key.fingerprint().equalsIgnoreCase(stored.fingerprint())) {
            final Optional<ArmoredKey> fresh = ScopeSnapshot.refresh(name, key, stored.armored());
            if (fresh.isPresent()) {
                stored = new ScopedKey(
                    stored.scope(), stored.keyIdHex(), stored.fingerprint(),
                    fresh.get().armored(), stored.state(), stored.requestedFor(),
                    stored.uploadedBy(), stored.uploadedAt(), stored.description()
                );
                scoped.put(key.keyIdHex(), stored);
                this.views.remove(name);
                final List<ScopedKey> rows = new ArrayList<>(scoped.values());
                ScopeSnapshot.refreshed(name, fresh.get(), stored.state(), rows);
                ScopeSnapshot.revocations(name, fresh.get(), rows);
            }
        }
        return ScopeSnapshot.offered(name, stored.state(), stored.fingerprint(), key);
    }

    @Override
    public synchronized Mark mark(final String scope) {
        final ScopeMark mark = this.marks.get(ScopedKeyring.scope(scope));
        final Mark res;
        if (mark == null) {
            res = Mark.NONE;
        } else {
            res = mark.mark();
        }
        return res;
    }

    @Override
    public synchronized void unsignedWaiting(final String scope, final String requestedFor) {
        final String name = ScopedKeyring.scope(scope);
        if (!this.marks.containsKey(name)) {
            this.marks.put(
                name, new ScopeMark(name, Mark.UNSIGNED_WAITING, requestedFor, null, Instant.now())
            );
            this.views.remove(name);
        }
    }

    @Override
    public synchronized List<ScopedKey> all() {
        final List<ScopedKey> all = new ArrayList<>();
        this.keys.values().forEach(scoped -> all.addAll(scoped.values()));
        all.sort(
            Comparator.comparing(ScopedKey::scope).thenComparing(ScopedKey::keyIdHex)
        );
        return all;
    }

    @Override
    public synchronized List<ScopeMark> marks() {
        return List.copyOf(this.marks.values());
    }

    @Override
    public synchronized void add(
        final String scope, final byte[] armored, final String description, final String actor
    ) {
        final String name = ScopedKeyring.scope(scope);
        ArmoredKey key = ArmoredKey.parse(armored);
        final Map<String, ScopedKey> scoped = this.keys.computeIfAbsent(name, any -> new TreeMap<>());
        final ScopedKey before = scoped.get(key.keyIdHex());
        final String asked;
        final String state;
        if (before == null) {
            asked = null;
            state = ScopeSnapshot.TRUSTED;
        } else {
            asked = before.requestedFor();
            key = key.over(before.fingerprint(), before.armored());
            state = ScopeSnapshot.added(
                before.state(), before.fingerprint(), key, new ArrayList<>(scoped.values())
            );
        }
        final List<ScopedKey> rows = new ArrayList<>(scoped.values());
        final List<String> old = ScopeSnapshot.retired(rows, key);
        final ScopedKey row = new ScopedKey(
            name, key.keyIdHex(), key.fingerprint(), key.armored(), state,
            asked, actor, Instant.now(), description
        );
        if (!old.isEmpty()) {
            final List<String> wider = ScopeSnapshot.widened(rows, row, old);
            if (!wider.isEmpty()) {
                throw new ScopedKeyring.Widening(name, key.keyIdHex(), old, wider);
            }
        }
        old.forEach(scoped::remove);
        scoped.put(key.keyIdHex(), row);
        this.views.remove(name);
        ScopeSnapshot.retiredRows(name, key.keyIdHex(), old, actor);
        ScopeSnapshot.revocations(name, key, new ArrayList<>(scoped.values()));
    }

    @Override
    public synchronized boolean approve(
        final String scope, final String keyIdHex, final String actor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final Map<String, ScopedKey> scoped = this.keys.get(name);
        final String id = ScopedKeyring.keyIdHex(keyIdHex);
        boolean res = false;
        if (scoped != null) {
            final ScopedKey row = scoped.get(id);
            if (row != null && ScopeSnapshot.PENDING.equals(row.state())) {
                scoped.put(
                    id,
                    new ScopedKey(
                        row.scope(), row.keyIdHex(), row.fingerprint(), row.armored(),
                        ScopeSnapshot.TRUSTED, row.requestedFor(), row.uploadedBy(),
                        row.uploadedAt(), row.description()
                    )
                );
                this.views.remove(name);
                res = true;
            }
        }
        return res;
    }

    @Override
    public synchronized Dropped drop(
        final String scope, final String keyIdHex, final boolean keepTrusted, final String actor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final String id = ScopedKeyring.keyIdHex(keyIdHex);
        final Map<String, ScopedKey> scoped = this.keys.get(name);
        Dropped res = Dropped.none();
        if (scoped != null) {
            final List<ScopedKey> rows = new ArrayList<>(scoped.values());
            final List<String> gone = ScopeSnapshot.dropped(rows, id);
            if (keepTrusted && ScopeSnapshot.lastTrusted(rows, gone)) {
                res = Dropped.refused();
            } else if (!gone.isEmpty()) {
                gone.forEach(scoped::remove);
                this.views.remove(name);
                ScopeSnapshot.droppedRows(name, id, gone);
                res = Dropped.rows(gone);
            }
        }
        return res;
    }

    @Override
    public synchronized void setMark(final String scope, final Mark mark, final String actor) {
        final String name = ScopedKeyring.scope(scope);
        final Mark before = this.mark(name);
        if (mark == Mark.NONE) {
            this.marks.remove(name);
        } else {
            String asked = null;
            if (this.marks.containsKey(name)) {
                asked = this.marks.get(name).requestedFor();
            }
            this.marks.put(name, new ScopeMark(name, mark, asked, actor, Instant.now()));
        }
        if (before != mark) {
            this.views.remove(name);
        }
    }

    @Override
    public synchronized void invalidate() {
        this.views.clear();
    }

    /**
     * Store a key as it is, without parsing or checking it (tests: a key
     * whose 64-bit id collides with another key's cannot be generated).
     *
     * @param key Stored key
     */
    synchronized void store(final ScopedKey key) {
        this.keys.computeIfAbsent(key.scope(), any -> new TreeMap<>()).put(key.keyIdHex(), key);
        this.views.remove(key.scope());
    }

    /**
     * What a scope holds now.
     *
     * @param scope Scope, in lower case
     * @return Snapshot of the scope
     */
    private synchronized ScopeSnapshot view(final String scope) {
        return this.views.computeIfAbsent(
            scope,
            name -> new ScopeSnapshot(
                new ArrayList<>(this.keys.getOrDefault(name, Map.of()).values()),
                this.mark(name)
            )
        );
    }
}
