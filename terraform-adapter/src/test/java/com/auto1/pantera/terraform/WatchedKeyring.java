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

import com.auto1.pantera.security.pgp.InMemoryScopedKeyring;
import com.auto1.pantera.security.pgp.KeyringStore;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A keyring of a test: an {@link InMemoryScopedKeyring} that counts offers
 * and can be made to fail the way a store that cannot be read fails.
 *
 * @since 2.2.21
 */
final class WatchedKeyring implements ScopedKeyring {

    /**
     * The keyring.
     */
    private final ScopedKeyring origin = new InMemoryScopedKeyring();

    /**
     * Offers made.
     */
    private final AtomicInteger offers = new AtomicInteger();

    /**
     * Whether reads fail.
     */
    private final AtomicBoolean broken = new AtomicBoolean();

    /**
     * Offers made so far.
     *
     * @return Count
     */
    int offers() {
        return this.offers.get();
    }

    /**
     * Make every read fail from now on.
     */
    void breakDown() {
        this.broken.set(true);
    }

    @Override
    public KeyringStore trusted(final String scope) {
        this.check();
        final KeyringStore store = this.origin.trusted(scope);
        return new KeyringStore() {
            @Override
            public java.util.Optional<org.bouncycastle.openpgp.PGPPublicKey> findByKeyId(
                final long keyId
            ) {
                WatchedKeyring.this.check();
                return store.findByKeyId(keyId);
            }

            @Override
            public java.util.OptionalLong validSeconds(final long keyId) {
                WatchedKeyring.this.check();
                return store.validSeconds(keyId);
            }
        };
    }

    @Override
    public List<ScopedKey> trustedKeys(final String scope) {
        this.check();
        return this.origin.trustedKeys(scope);
    }

    @Override
    public Trust trust(final String scope, final long keyId) {
        this.check();
        return this.origin.trust(scope, keyId);
    }

    @Override
    public Trust offer(final String scope, final byte[] armored, final String requestedFor) {
        this.check();
        this.offers.incrementAndGet();
        return this.origin.offer(scope, armored, requestedFor);
    }

    @Override
    public Mark mark(final String scope) {
        this.check();
        return this.origin.mark(scope);
    }

    @Override
    public void unsignedWaiting(final String scope, final String requestedFor) {
        this.check();
        this.origin.unsignedWaiting(scope, requestedFor);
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
        this.origin.add(scope, armored, description, actor);
    }

    @Override
    public boolean approve(final String scope, final String keyIdHex, final String actor) {
        return this.origin.approve(scope, keyIdHex, actor);
    }

    @Override
    public Dropped drop(
        final String scope, final String keyIdHex, final boolean keepTrusted, final String actor
    ) {
        return this.origin.drop(scope, keyIdHex, keepTrusted, actor);
    }

    @Override
    public void setMark(final String scope, final Mark mark, final String actor) {
        this.origin.setMark(scope, mark, actor);
    }

    @Override
    public void invalidate() {
        this.origin.invalidate();
    }

    /**
     * Fail as a store that cannot be read.
     */
    private void check() {
        if (this.broken.get()) {
            throw new IllegalStateException("The keyring cannot be read");
        }
    }
}
