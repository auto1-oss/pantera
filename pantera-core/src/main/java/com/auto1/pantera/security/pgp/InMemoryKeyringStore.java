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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;

/**
 * In-memory {@link KeyringStore} backed by a {@link ConcurrentHashMap}, used
 * by tests. The keyring of a running node is {@link ScopedKeyrings#active()}.
 *
 * @since 2.2.0
 */
public final class InMemoryKeyringStore implements KeyringStore {

    /** Map from long key ID to the parsed public key. */
    private final Map<Long, PGPPublicKey> byId = new ConcurrentHashMap<>();

    /**
     * Map from long key ID to how long the key is valid, decided when it
     * was added; a key without a verified self-signature or binding has none.
     */
    private final Map<Long, Long> valid = new ConcurrentHashMap<>();

    @Override
    public Optional<PGPPublicKey> findByKeyId(final long keyId) {
        return Optional.ofNullable(this.byId.get(keyId));
    }

    @Override
    public OptionalLong validSeconds(final long keyId) {
        final Long seconds = this.valid.get(keyId);
        final OptionalLong res;
        if (seconds == null) {
            res = OptionalLong.empty();
        } else {
            res = OptionalLong.of(seconds);
        }
        return res;
    }

    /**
     * Add an ASCII-armored public key block to the store. The block may
     * contain a single key or a key ring (a master + sub-keys); every key
     * is indexed by its long key ID. No key flags, revocations or subkey
     * back-signatures are checked: this store is not used for verification;
     * verification goes through {@link ScopedKeyring#trusted(String)}, which
     * reads every key through {@link ArmoredKey#keys}.
     *
     * @param asciiArmored ASCII-armored {@code -----BEGIN PGP PUBLIC KEY
     *                     BLOCK-----} bytes
     * @throws IOException on IO failure
     * @throws PGPException on PGP decoding failure
     */
    public void addAsciiArmored(final byte[] asciiArmored)
        throws IOException, PGPException {
        Objects.requireNonNull(asciiArmored, "asciiArmored");
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(asciiArmored)
        )) {
            final PGPPublicKeyRingCollection rings =
                new BcPGPPublicKeyRingCollection(decoder);
            final Iterator<PGPPublicKeyRing> ringIter = rings.getKeyRings();
            while (ringIter.hasNext()) {
                final PGPPublicKeyRing ring = ringIter.next();
                final Iterator<PGPPublicKey> keyIter = ring.getPublicKeys();
                while (keyIter.hasNext()) {
                    final PGPPublicKey key = keyIter.next();
                    this.byId.put(key.getKeyID(), key);
                    // Decided now, on this call's own objects: a check never
                    // verifies a self-signature of a shared key.
                    final OptionalLong seconds =
                        SelfSignatures.validity(ring.getPublicKey(), key);
                    if (seconds.isPresent()) {
                        this.valid.put(key.getKeyID(), seconds.getAsLong());
                    } else {
                        this.valid.remove(key.getKeyID());
                    }
                }
            }
        }
    }

    /**
     * Remove every key from the store. Used by tests to reset state.
     */
    public void clear() {
        this.byId.clear();
        this.valid.clear();
    }

    /**
     * @return Number of indexed keys
     */
    public int size() {
        return this.byId.size();
    }

    /**
     * Parse an ASCII-armored public key block and describe every key it
     * contains (a master key plus any sub-keys) — one {@link KeyDescriptor}
     * per key, each carrying the same original armored text. Used by the
     * admin keyring-upload endpoint to derive the
     * {@code key_id_hex}/{@code fingerprint} pair(s) to persist, without
     * duplicating this parsing logic in {@code pantera-main}.
     *
     * @param asciiArmored ASCII-armored public key block bytes
     * @return One descriptor per key found in the block
     * @throws IOException on IO failure
     * @throws PGPException on PGP decoding failure
     */
    public static List<KeyDescriptor> describeKeys(final byte[] asciiArmored)
        throws IOException, PGPException {
        Objects.requireNonNull(asciiArmored, "asciiArmored");
        final List<KeyDescriptor> descriptors = new ArrayList<>();
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(asciiArmored)
        )) {
            final PGPPublicKeyRingCollection rings = new BcPGPPublicKeyRingCollection(decoder);
            final Iterator<PGPPublicKeyRing> ringIter = rings.getKeyRings();
            while (ringIter.hasNext()) {
                final Iterator<PGPPublicKey> keyIter = ringIter.next().getPublicKeys();
                while (keyIter.hasNext()) {
                    descriptors.add(describe(keyIter.next()));
                }
            }
        }
        return descriptors;
    }

    /**
     * @param key Parsed public key
     * @return Descriptor with the 16-char uppercase hex long key id and the
     *         40-char uppercase hex SHA-1 fingerprint
     */
    private static KeyDescriptor describe(final PGPPublicKey key) {
        final StringBuilder fingerprint = new StringBuilder(40);
        for (final byte b : key.getFingerprint()) {
            fingerprint.append(String.format(Locale.ROOT, "%02X", b));
        }
        return new KeyDescriptor(
            String.format(Locale.ROOT, "%016X", key.getKeyID()),
            fingerprint.toString()
        );
    }

    /**
     * A single key's identity, as derived from an uploaded ASCII-armored
     * block.
     *
     * @param keyIdHex 16-char uppercase hex long key id
     * @param fingerprintHex 40-char uppercase hex SHA-1 fingerprint
     */
    public record KeyDescriptor(String keyIdHex, String fingerprintHex) {
    }
}
