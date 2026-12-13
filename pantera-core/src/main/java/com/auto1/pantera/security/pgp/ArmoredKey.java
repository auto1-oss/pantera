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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPUserAttributeSubpacketVector;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;

/**
 * One OpenPGP public key (a primary key with its subkeys) as the scoped
 * keyring stores it: the id and fingerprint of the primary key, and the key
 * armored again from what was kept.
 *
 * <p>Only what the primary key verifiably signed is kept
 * ({@link #parse(byte[])}): on the primary key, its revocations, its
 * direct-key signatures and its user ids with their certifications by the
 * primary key itself; on each subkey, its bindings and revocations by the
 * primary key. User ids without such a certification, certifications by
 * other keys, user attributes, and subkeys the primary key neither bound nor
 * revoked are dropped, as is every signature that does not verify. So a
 * copy of a key can tell nothing about it that its owner did not sign, and
 * a stored key does not grow with certifications others add to a published
 * copy. A key takes at most {@value #MAX_BYTES} bytes.</p>
 *
 * <p>Two copies of one key (the same primary key) can be joined: what its
 * owner publishes later, a new subkey, a later expiry or a revocation,
 * reaches the stored copy.</p>
 *
 * @since 2.2.21
 */
public final class ArmoredKey {

    /**
     * The most bytes a key takes, as given and as stored (ASCII-armored).
     */
    public static final int MAX_BYTES = 64 * 1024;

    /**
     * Length of a v4 fingerprint in bytes; the table keeps 40 hex digits.
     */
    private static final int FINGERPRINT = 20;

    /**
     * The key.
     */
    private final PGPPublicKeyRing ring;

    /**
     * Ctor.
     *
     * @param ring The key
     */
    private ArmoredKey(final PGPPublicKeyRing ring) {
        this.ring = ring;
    }

    /**
     * A key that may verify a signature, with the primary key that holds it.
     *
     * @param key The key or subkey
     * @param primary Its primary key; the key itself for a primary key
     */
    public record Signer(PGPPublicKey key, PGPPublicKey primary) {
    }

    /**
     * Parse one public key, keeping only what its primary key verifiably
     * signed.
     *
     * @param data One OpenPGP public key, ASCII-armored or binary, of at
     *  most {@value #MAX_BYTES} bytes
     * @return The key
     * @throws IllegalArgumentException When data is not exactly one v4 public
     *  key, or takes more than {@value #MAX_BYTES} bytes as given or as kept
     */
    public static ArmoredKey parse(final byte[] data) {
        Objects.requireNonNull(data, "data");
        if (data.length > ArmoredKey.MAX_BYTES) {
            throw new IllegalArgumentException(
                "An OpenPGP public key of at most " + ArmoredKey.MAX_BYTES
                    + " bytes is expected, got " + data.length
            );
        }
        final List<PGPPublicKeyRing> rings;
        try {
            rings = ArmoredKey.rings(data);
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Not an OpenPGP public key", err);
        }
        if (rings.size() != 1) {
            throw new IllegalArgumentException(
                "Expected one OpenPGP public key, found " + rings.size()
            );
        }
        if (rings.get(0).getPublicKey().getFingerprint().length != ArmoredKey.FINGERPRINT) {
            throw new IllegalArgumentException("Only OpenPGP v4 public keys are supported");
        }
        final ArmoredKey key;
        try {
            key = new ArmoredKey(ArmoredKey.kept(rings.get(0)));
        } catch (final PGPException | RuntimeException err) {
            throw new IllegalArgumentException("The OpenPGP public key cannot be read", err);
        }
        if (!key.fits()) {
            throw new IllegalArgumentException(
                "The OpenPGP public key takes more than " + ArmoredKey.MAX_BYTES
                    + " bytes ASCII-armored"
            );
        }
        return key;
    }

    /**
     * The keys of stored armored keys that may verify a data signature, by
     * key id, with their primary keys.
     *
     * <p>A primary key that revoked itself (a {@code KEY_REVOCATION}
     * signature that verifies) gives none, not even its subkeys. Otherwise:
     * the primary key, unless its newest verified self-signature states key
     * flags without {@code SIGN_DATA}; and each subkey whose newest binding
     * by the primary key verifies and, when it states key flags, includes
     * {@code SIGN_DATA}, and that the primary key did not revoke. Only
     * signatures that verify count ({@link SelfSignatures}). Whether a key had
     * expired is a question of the signature's time, which
     * {@link PgpVerifier} answers.</p>
     *
     * @param armored ASCII-armored public keys as stored
     * @return Keys and subkeys fit to verify, by their 64-bit id
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static Map<Long, Signer> keys(final String armored) {
        final Map<Long, Signer> keys = new HashMap<>();
        try {
            for (final PGPPublicKeyRing ring
                : ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8))) {
                keys.putAll(ArmoredKey.index(ring));
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Stored OpenPGP key cannot be read", err);
        }
        return keys;
    }

    /**
     * Whether stored armored keys hold a key that may verify a data
     * signature: {@link #keys(String)} is not empty.
     *
     * @param armored ASCII-armored public keys as stored
     * @return Whether one of the keys may verify
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static boolean usable(final String armored) {
        return !ArmoredKey.keys(armored).isEmpty();
    }

    /**
     * A 64-bit key id as 16 upper-case hex digits.
     *
     * @param keyId Key id
     * @return Hex key id
     */
    public static String hex(final long keyId) {
        return String.format(Locale.ROOT, "%016X", keyId);
    }

    /**
     * Id of the primary key.
     *
     * @return 16 upper-case hex digits
     */
    public String keyIdHex() {
        return ArmoredKey.hex(this.ring.getPublicKey().getKeyID());
    }

    /**
     * Fingerprint of the primary key.
     *
     * @return 40 upper-case hex digits
     */
    public String fingerprint() {
        final StringBuilder hex = new StringBuilder(ArmoredKey.FINGERPRINT * 2);
        for (final byte part : this.ring.getPublicKey().getFingerprint()) {
            hex.append(String.format(Locale.ROOT, "%02X", part));
        }
        return hex.toString();
    }

    /**
     * The key, ASCII-armored from what was kept: nothing around it or
     * beside it in the data it came from is kept.
     *
     * @return ASCII-armored public key block
     */
    public String armored() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            this.ring.encode(armor);
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return bytes.toString(StandardCharsets.US_ASCII);
    }

    /**
     * Whether the key may verify a data signature: {@link #keys(String)}
     * would give at least one key for it. A key that may not is never pinned
     * on first use.
     *
     * @return Whether the key may verify
     */
    public boolean usable() {
        return !ArmoredKey.index(this.ring).isEmpty();
    }

    /**
     * Whether the key fits in the store: at most {@value #MAX_BYTES} bytes
     * ASCII-armored.
     *
     * @return Whether it fits
     */
    public boolean fits() {
        return this.armored().length() <= ArmoredKey.MAX_BYTES;
    }

    /**
     * The stored copy of this key with what this copy adds to it: the
     * certifications, subkeys and revocations this copy has, and the stored
     * one does not. This copy holds only what its primary key signed
     * ({@link #parse(byte[])}).
     *
     * @param stored ASCII-armored stored copy
     * @return The joined key; empty when the stored copy is not one key with
     *  the same primary key, or already has everything this copy has
     * @throws IllegalArgumentException When the copies cannot be joined
     */
    public Optional<ArmoredKey> refreshes(final String stored) {
        return ArmoredKey.copy(stored, this.ring).flatMap(
            before -> {
                // Encoded before the join: Bouncy Castle's join adds to the
                // user id certifications of its first argument.
                final byte[] was = ArmoredKey.encoded(before);
                final PGPPublicKeyRing joined = ArmoredKey.join(before, this.ring);
                final Optional<ArmoredKey> res;
                if (Arrays.equals(ArmoredKey.encoded(joined), was)) {
                    res = Optional.empty();
                } else {
                    res = Optional.of(new ArmoredKey(joined));
                }
                return res;
            }
        );
    }

    /**
     * This key as it is to be stored in the place of a stored copy: joined
     * with it when it is the same key, so nothing the stored copy carries,
     * a revocation above all, is lost; this key as it is otherwise.
     *
     * @param stored ASCII-armored stored copy
     * @return The key to store
     * @throws IllegalArgumentException When the copies cannot be joined, or
     *  the joined key takes more than {@value #MAX_BYTES} bytes
     */
    public ArmoredKey over(final String stored) {
        final ArmoredKey res = ArmoredKey.copy(stored, this.ring)
            .map(before -> new ArmoredKey(ArmoredKey.join(before, this.ring)))
            .orElse(this);
        if (!res.fits()) {
            throw new IllegalArgumentException(
                "The OpenPGP public key joined with its stored copy takes more than "
                    + ArmoredKey.MAX_BYTES + " bytes ASCII-armored"
            );
        }
        return res;
    }

    /**
     * The keys of one key that may verify a data signature: see
     * {@link #keys(String)}.
     *
     * @param ring The key
     * @return Keys and subkeys fit to verify, by their 64-bit id
     */
    private static Map<Long, Signer> index(final PGPPublicKeyRing ring) {
        final Map<Long, Signer> keys = new HashMap<>();
        final PGPPublicKey primary = ring.getPublicKey();
        if (!SelfSignatures.revoked(primary)) {
            if (SelfSignatures.newest(primary).map(SelfSignatures::signs).orElse(true)) {
                keys.put(primary.getKeyID(), new Signer(primary, primary));
            }
            final Iterator<PGPPublicKey> iter = ring.getPublicKeys();
            while (iter.hasNext()) {
                final PGPPublicKey key = iter.next();
                if (key.getKeyID() != primary.getKeyID()
                    && !SelfSignatures.revoked(primary, key)
                    && SelfSignatures.binding(primary, key).map(SelfSignatures::signs)
                        .orElse(false)) {
                    keys.put(key.getKeyID(), new Signer(key, primary));
                }
            }
        }
        return keys;
    }

    /**
     * A key reduced to what its primary key verifiably signed: see the
     * class description.
     *
     * @param ring The key as given
     * @return The key as kept
     * @throws PGPException On a PGP failure
     */
    private static PGPPublicKeyRing kept(final PGPPublicKeyRing ring) throws PGPException {
        final PGPPublicKey primary = ring.getPublicKey();
        PGPPublicKey own = primary;
        for (final PGPSignature sig : ArmoredKey.list(primary.getKeySignatures())) {
            final int type = sig.getSignatureType();
            if (type != PGPSignature.KEY_REVOCATION && type != PGPSignature.DIRECT_KEY
                || !SelfSignatures.verifies(sig, primary, null)) {
                own = PGPPublicKey.removeCertification(own, sig);
            }
        }
        for (final byte[] id : ArmoredKey.list(primary.getRawUserIDs())) {
            final List<PGPSignature> dropped = new ArrayList<>();
            boolean certified = false;
            for (final PGPSignature sig : ArmoredKey.list(primary.getSignaturesForID(id))) {
                if (PGPSignature.isCertification(sig.getSignatureType())
                    && SelfSignatures.certifies(sig, id, primary)) {
                    certified = true;
                } else {
                    dropped.add(sig);
                }
            }
            if (certified) {
                for (final PGPSignature sig : dropped) {
                    own = PGPPublicKey.removeCertification(own, id, sig);
                }
            } else {
                own = PGPPublicKey.removeCertification(own, id);
            }
        }
        for (final PGPUserAttributeSubpacketVector attr
            : ArmoredKey.list(primary.getUserAttributes())) {
            own = PGPPublicKey.removeCertification(own, attr);
        }
        final List<PGPPublicKey> keys = new ArrayList<>();
        keys.add(own);
        for (final PGPPublicKey key : ArmoredKey.list(ring.getPublicKeys())) {
            if (key.getKeyID() != primary.getKeyID()) {
                ArmoredKey.keptSubkey(primary, key).ifPresent(keys::add);
            }
        }
        return new PGPPublicKeyRing(keys);
    }

    /**
     * A subkey reduced to its bindings and revocations by the primary key
     * that verify; none when it has neither.
     *
     * @param primary Primary key
     * @param subkey Subkey as given
     * @return The subkey as kept
     */
    private static Optional<PGPPublicKey> keptSubkey(
        final PGPPublicKey primary, final PGPPublicKey subkey
    ) {
        PGPPublicKey own = subkey;
        boolean signed = false;
        for (final PGPSignature sig : ArmoredKey.list(subkey.getKeySignatures())) {
            final int type = sig.getSignatureType();
            if ((type == PGPSignature.SUBKEY_BINDING || type == PGPSignature.SUBKEY_REVOCATION)
                && SelfSignatures.verifies(sig, primary, subkey)) {
                signed = true;
            } else {
                own = PGPPublicKey.removeCertification(own, sig);
            }
        }
        final Optional<PGPPublicKey> res;
        if (signed) {
            res = Optional.of(own);
        } else {
            res = Optional.empty();
        }
        return res;
    }

    /**
     * The items of an iterator, read at once, so that the key they come from
     * can be copied with changes while they are looked at.
     *
     * @param iter Iterator, or null for none
     * @param <T> Item type
     * @return Items
     */
    private static <T> List<T> list(final Iterator<T> iter) {
        final List<T> items = new ArrayList<>();
        while (iter != null && iter.hasNext()) {
            items.add(iter.next());
        }
        return items;
    }

    /**
     * A stored copy of a key, as kept.
     *
     * @param stored ASCII-armored stored copy
     * @param ring The key
     * @return The stored copy, when it is one key with the same primary key
     */
    private static Optional<PGPPublicKeyRing> copy(
        final String stored, final PGPPublicKeyRing ring
    ) {
        Optional<PGPPublicKeyRing> res;
        try {
            res = Optional.of(ArmoredKey.parse(stored.getBytes(StandardCharsets.UTF_8)).ring)
                .filter(
                    before -> Arrays.equals(
                        before.getPublicKey().getFingerprint(), ring.getPublicKey().getFingerprint()
                    )
                );
        } catch (final IllegalArgumentException err) {
            res = Optional.empty();
        }
        return res;
    }

    /**
     * Two copies of one key joined: every certification, subkey and
     * revocation of either. The first copy is changed by the join.
     *
     * @param stored Stored copy
     * @param offered Other copy
     * @return Joined key
     * @throws IllegalArgumentException When the copies cannot be joined
     */
    private static PGPPublicKeyRing join(
        final PGPPublicKeyRing stored, final PGPPublicKeyRing offered
    ) {
        try {
            return PGPPublicKeyRing.join(stored, offered);
        } catch (final PGPException | RuntimeException err) {
            throw new IllegalArgumentException(
                "The OpenPGP key cannot be joined with its stored copy", err
            );
        }
    }

    /**
     * A key, binary.
     *
     * @param ring The key
     * @return Its encoding
     */
    private static byte[] encoded(final PGPPublicKeyRing ring) {
        try {
            return ring.getEncoded();
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }

    /**
     * The public key rings in data.
     *
     * @param data ASCII-armored or binary public keys
     * @return Key rings
     * @throws IOException When the data cannot be read
     * @throws PGPException When the data holds something else than public keys
     */
    private static List<PGPPublicKeyRing> rings(final byte[] data)
        throws IOException, PGPException {
        final List<PGPPublicKeyRing> rings = new ArrayList<>(1);
        try (InputStream decoder = PGPUtil.getDecoderStream(new ByteArrayInputStream(data))) {
            final Iterator<PGPPublicKeyRing> iter =
                new BcPGPPublicKeyRingCollection(decoder).getKeyRings();
            while (iter.hasNext()) {
                rings.add(iter.next());
            }
        }
        return rings;
    }
}
