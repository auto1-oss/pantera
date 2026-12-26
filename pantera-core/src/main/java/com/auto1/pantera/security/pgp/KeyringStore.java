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

import java.util.Optional;
import java.util.OptionalLong;
import org.bouncycastle.openpgp.PGPPublicKey;

/**
 * Trusted-key lookup for {@link PgpVerifier} — the T-S03 keyring
 * abstraction.
 *
 * <p>Implementations resolve a long key ID (the 64-bit identifier in
 * the OpenPGP signature packet, returned by
 * {@link org.bouncycastle.openpgp.PGPSignature#getKeyID()}) to its
 * registered ASCII-armored public key. Returning {@link Optional#empty()}
 * means "no admin has uploaded a key with that ID" — the verifier maps
 * that to {@link PgpVerifier.Result#UNTRUSTED_KEY}.
 *
 * <p>Provided implementations:
 * <ul>
 *   <li>{@link ScopedKeyring#trusted(String)} — the trusted keys of one
 *       scope of the keyring ({@code pgp_keyring}, kept through the admin
 *       REST endpoint), found by the id of a key or of a subkey.</li>
 *   <li>{@link InMemoryKeyringStore} — for tests.</li>
 * </ul>
 *
 * @since 2.2.0
 */
public interface KeyringStore {

    /**
     * Find a trusted public key by its 64-bit long key ID.
     *
     * @param keyId Long key ID from the signature packet
     * @return Matching public key, or empty when not registered
     */
    Optional<PGPPublicKey> findByKeyId(long keyId);

    /**
     * How long a stored key is valid after its creation, as its primary key
     * verifiably said when the key was indexed: the expiry of the primary
     * key's newest verified self-signature for a primary key, of the newest
     * verified binding for a subkey, cut at its primary key's expiry (a
     * subkey is valid only while its primary key is). {@link PgpVerifier}
     * reads it on every
     * check and never verifies a self-signature itself: verifying changes the
     * state of a signature object, and stored keys are shared by every check.
     *
     * <p>The default knows nothing, so a store that does not decide it
     * verifies nothing (fails closed).</p>
     *
     * @param keyId Long key ID of a stored key or subkey
     * @return Seconds, zero for ever; empty when the key may not verify (no
     *  verified self-signature or binding) or is not stored
     */
    default OptionalLong validSeconds(final long keyId) {
        return OptionalLong.empty();
    }
}
