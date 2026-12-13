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

import com.auto1.pantera.http.log.EcsLogger;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.bouncycastle.openpgp.PGPPublicKey;

/**
 * What one scope of a {@link ScopedKeyring} holds, read at one moment: its
 * keys, indexed by the id of every key and subkey, and its mark. Only keys in
 * state {@code trusted} are handed out for verification; a pending key, or a
 * subkey of one, is only ever {@link ScopedKeyring.Trust#PENDING}.
 *
 * @since 2.2.21
 */
public final class ScopeSnapshot {

    /**
     * State of a trusted key.
     */
    public static final String TRUSTED = "trusted";

    /**
     * State of a pending key.
     */
    public static final String PENDING = "pending";

    /**
     * Trusted keys of the scope.
     */
    private final List<ScopedKeyring.ScopedKey> keys;

    /**
     * Trusted keys and subkeys by key id.
     */
    private final Map<Long, PGPPublicKey> trusted;

    /**
     * Ids of pending keys and subkeys.
     */
    private final Set<Long> pending;

    /**
     * Mark of the scope.
     */
    private final ScopedKeyring.Mark mark;

    /**
     * Ctor.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param mark Mark of the scope
     */
    public ScopeSnapshot(final List<ScopedKeyring.ScopedKey> rows, final ScopedKeyring.Mark mark) {
        this.keys = rows.stream()
            .filter(row -> ScopeSnapshot.TRUSTED.equals(row.state()))
            .sorted(Comparator.comparing(ScopedKeyring.ScopedKey::keyIdHex))
            .collect(Collectors.toUnmodifiableList());
        this.trusted = new HashMap<>();
        this.pending = new HashSet<>();
        for (final ScopedKeyring.ScopedKey row : rows) {
            final Map<Long, PGPPublicKey> parsed = ScopeSnapshot.parsed(row);
            if (ScopeSnapshot.TRUSTED.equals(row.state())) {
                this.trusted.putAll(parsed);
            } else {
                this.pending.addAll(parsed.keySet());
            }
        }
        this.mark = mark;
    }

    /**
     * What the scope says about a key.
     *
     * @param keyId Id of a key or subkey
     * @return Trust of the key
     */
    public ScopedKeyring.Trust trust(final long keyId) {
        final ScopedKeyring.Trust res;
        if (this.trusted.containsKey(keyId)) {
            res = ScopedKeyring.Trust.TRUSTED;
        } else if (this.pending.contains(keyId)) {
            res = ScopedKeyring.Trust.PENDING;
        } else {
            res = ScopedKeyring.Trust.UNKNOWN;
        }
        return res;
    }

    /**
     * A trusted key or subkey.
     *
     * @param keyId Id of the key or subkey
     * @return The key, when the scope trusts it
     */
    public Optional<PGPPublicKey> trustedKey(final long keyId) {
        return Optional.ofNullable(this.trusted.get(keyId));
    }

    /**
     * The trusted keys.
     *
     * @return Trusted keys, ordered by key id
     */
    public List<ScopedKeyring.ScopedKey> trustedKeys() {
        return this.keys;
    }

    /**
     * The mark of the scope.
     *
     * @return Mark
     */
    public ScopedKeyring.Mark mark() {
        return this.mark;
    }

    /**
     * What an offer of a key comes to, given the key the scope holds under
     * its id. A different key under the same 64-bit id (a collision) is not
     * stored and never trusted: only the stored key can be. A collision is
     * logged.
     *
     * @param scope Scope, in lower case
     * @param state State of the stored key
     * @param fingerprint Fingerprint of the stored key
     * @param offered The offered key
     * @return {@link ScopedKeyring.Trust#TRUSTED} when the stored key is the
     *  offered one and trusted, {@link ScopedKeyring.Trust#PENDING} otherwise
     */
    public static ScopedKeyring.Trust offered(
        final String scope, final String state, final String fingerprint,
        final ArmoredKey offered
    ) {
        final boolean same = offered.fingerprint().equalsIgnoreCase(fingerprint);
        if (!same) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "A different PGP key arrived under the id of a stored key and is not trusted:"
                        + " scope " + scope + ", key " + offered.keyIdHex()
                        + ", stored fingerprint " + fingerprint
                        + ", offered fingerprint " + offered.fingerprint()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_id_collision")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
        final ScopedKeyring.Trust res;
        if (same && ScopeSnapshot.TRUSTED.equals(state)) {
            res = ScopedKeyring.Trust.TRUSTED;
        } else {
            res = ScopedKeyring.Trust.PENDING;
        }
        return res;
    }

    /**
     * Keys and subkeys of a stored key. A stored key that cannot be read
     * stands for no key: it is logged and verifies nothing.
     *
     * @param row Stored key
     * @return Keys and subkeys by id
     */
    private static Map<Long, PGPPublicKey> parsed(final ScopedKeyring.ScopedKey row) {
        Map<Long, PGPPublicKey> res;
        try {
            res = ArmoredKey.keys(row.armored());
        } catch (final IllegalArgumentException err) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "Stored PGP key cannot be read and is ignored: scope " + row.scope()
                        + ", key " + row.keyIdHex()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_read")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
            res = Map.of();
        }
        return res;
    }
}
