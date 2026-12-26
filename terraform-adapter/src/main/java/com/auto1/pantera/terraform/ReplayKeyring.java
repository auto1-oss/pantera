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
package com.auto1.pantera.terraform;

import com.auto1.pantera.security.pgp.ArmoredKey;
import com.auto1.pantera.security.pgp.KeyringStore;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.util.List;

/**
 * The keyring as a Troubleshoot replay sees it: it reads the keyring and
 * writes nothing. An offer stores no key and only predicts what the keyring
 * would answer a client's request; a scope is never marked; an admin's
 * change is refused.
 *
 * @since 2.2.21
 */
final class ReplayKeyring implements ScopedKeyring {

    /**
     * The keyring.
     */
    private final ScopedKeyring origin;

    /**
     * Ctor.
     *
     * @param origin The keyring
     */
    ReplayKeyring(final ScopedKeyring origin) {
        this.origin = origin;
    }

    @Override
    public KeyringStore trusted(final String scope) {
        return this.origin.trusted(scope);
    }

    @Override
    public List<ScopedKey> trustedKeys(final String scope) {
        return this.origin.trustedKeys(scope);
    }

    @Override
    public Trust trust(final String scope, final long keyId) {
        return this.origin.trust(scope, keyId);
    }

    /**
     * What an offer would come to, without storing anything: a key the scope
     * trusts stays trusted (a refresh is not made either); a key of a scope
     * that trusts another, a key that may not sign, or one that waits already
     * would be pending; otherwise it would be pinned on first use.
     *
     * @param scope Scope
     * @param armored The key
     * @param requestedFor What asked
     * @return The predicted trust
     */
    @Override
    public Trust offer(final String scope, final byte[] armored, final String requestedFor) {
        final String name = ScopedKeyring.scope(scope);
        final ArmoredKey key = ArmoredKey.parse(armored);
        final List<ScopedKey> held = this.origin.trustedKeys(name);
        final Trust res;
        if (held.stream().anyMatch(row -> row.fingerprint().equalsIgnoreCase(key.fingerprint()))) {
            res = Trust.TRUSTED;
        } else if (!held.isEmpty() || !key.usable() || this.waiting(name, key)) {
            res = Trust.PENDING;
        } else {
            res = Trust.TRUSTED;
        }
        return res;
    }

    @Override
    public Mark mark(final String scope) {
        return this.origin.mark(scope);
    }

    @Override
    public void unsignedWaiting(final String scope, final String requestedFor) {
        // A replay marks nothing.
    }

    @Override
    public List<ScopedKey> all() {
        return this.origin.all();
    }

    @Override
    public List<ScopeMark> marks() {
        return this.origin.marks();
    }

    @Override
    public void add(
        final String scope, final byte[] armored, final String description, final String actor
    ) {
        throw ReplayKeyring.refused();
    }

    @Override
    public boolean approve(final String scope, final String keyIdHex, final String actor) {
        throw ReplayKeyring.refused();
    }

    @Override
    public Dropped drop(
        final String scope, final String keyIdHex, final boolean keepTrusted, final String actor
    ) {
        throw ReplayKeyring.refused();
    }

    @Override
    public void setMark(final String scope, final Mark mark, final String actor) {
        throw ReplayKeyring.refused();
    }

    @Override
    public void invalidate() {
        // Nothing is cached here.
    }

    /**
     * Whether the scope holds a key as pending already.
     *
     * @param scope Scope
     * @param key The key
     * @return True when one of its keys is pending
     */
    private boolean waiting(final String scope, final ArmoredKey key) {
        return ArmoredKey.keys(key.armored()).keySet().stream()
            .anyMatch(id -> this.origin.trust(scope, id) == Trust.PENDING);
    }

    /**
     * Refusal of a change.
     *
     * @return Exception
     */
    private static UnsupportedOperationException refused() {
        return new UnsupportedOperationException("A replay changes no key");
    }
}
