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
import org.bouncycastle.bcpg.SignatureSubpacketTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;

/**
 * One OpenPGP public key (a primary key with its subkeys) as the scoped
 * keyring stores it: the id and fingerprint of the primary key, and the key
 * armored again from what was parsed. Two copies of one key (the same primary
 * key) can be joined: what a publisher adds later, a new subkey, a later
 * expiry or a revocation, reaches the stored copy. Whether what a copy adds
 * is valid is checked when the key is used ({@link #keys(String)}), so a
 * subkey or revocation that its primary key did not sign changes nothing.
 *
 * @since 2.2.21
 */
public final class ArmoredKey {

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
     * Parse one public key.
     *
     * @param data One OpenPGP public key, ASCII-armored or binary
     * @return The key
     * @throws IllegalArgumentException When data is not exactly one v4 public key
     */
    public static ArmoredKey parse(final byte[] data) {
        Objects.requireNonNull(data, "data");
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
        final PGPPublicKeyRing ring = rings.get(0);
        if (ring.getPublicKey().getFingerprint().length != ArmoredKey.FINGERPRINT) {
            throw new IllegalArgumentException("Only OpenPGP v4 public keys are supported");
        }
        return new ArmoredKey(ring);
    }

    /**
     * The keys of stored armored keys that may verify a signature, by key id.
     *
     * <p>A primary key that revoked itself (a {@code KEY_REVOCATION}
     * signature that verifies) gives none, not even its subkeys. A primary
     * key that did not gives itself, and each subkey it bound for signing:
     * a {@code SUBKEY_BINDING} signature that verifies against the primary
     * key, no {@code SUBKEY_REVOCATION} by the primary key that verifies, and,
     * when the newest valid binding states key flags, the flag
     * {@code SIGN_DATA}. Whether a key had expired is a question of the
     * signature's time, which {@link PgpVerifier} answers.</p>
     *
     * @param armored ASCII-armored public keys as stored
     * @return Keys and subkeys fit to verify, by their 64-bit id
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static Map<Long, PGPPublicKey> keys(final String armored) {
        final Map<Long, PGPPublicKey> keys = new HashMap<>();
        try {
            for (final PGPPublicKeyRing ring
                : ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8))) {
                final PGPPublicKey primary = ring.getPublicKey();
                if (ArmoredKey.revoked(primary)) {
                    continue;
                }
                keys.put(primary.getKeyID(), primary);
                final Iterator<PGPPublicKey> iter = ring.getPublicKeys();
                while (iter.hasNext()) {
                    final PGPPublicKey key = iter.next();
                    if (key.getKeyID() != primary.getKeyID() && ArmoredKey.signs(primary, key)) {
                        keys.put(key.getKeyID(), key);
                    }
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Stored OpenPGP key cannot be read", err);
        }
        return keys;
    }

    /**
     * Whether stored armored keys hold a key that may sign: see
     * {@link #usable()}.
     *
     * @param armored ASCII-armored public keys as stored
     * @return Whether one of the keys may sign
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static boolean usable(final String armored) {
        boolean res = false;
        try {
            final Iterator<PGPPublicKeyRing> rings =
                ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8)).iterator();
            while (!res && rings.hasNext()) {
                res = ArmoredKey.usable(rings.next());
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Stored OpenPGP key cannot be read", err);
        }
        return res;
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
     * The key, ASCII-armored from what was parsed: nothing around it or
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
     * Whether the key may sign anything: its primary key did not revoke
     * itself, and the primary key may sign data or binds a subkey for
     * signing ({@link #keys(String)}). The primary key may sign data unless
     * its newest valid self-signature states key flags without
     * {@code SIGN_DATA}. A key that may not sign verifies nothing and is
     * never pinned on first use.
     *
     * @return Whether the key may sign
     */
    public boolean usable() {
        return ArmoredKey.usable(this.ring);
    }

    /**
     * The stored copy of this key with what this copy adds to it: the
     * certifications, subkeys and revocations this copy has and the stored
     * one does not.
     *
     * @param stored ASCII-armored stored copy
     * @return The joined key; empty when the stored copy is not one key with
     *  the same primary key, or already has everything this copy has
     * @throws IllegalArgumentException When the copies cannot be joined
     */
    public Optional<ArmoredKey> refreshes(final String stored) {
        return ArmoredKey.copy(stored, this.ring).flatMap(
            before -> {
                final PGPPublicKeyRing joined = ArmoredKey.join(before, this.ring);
                final Optional<ArmoredKey> res;
                if (Arrays.equals(ArmoredKey.encoded(joined), ArmoredKey.encoded(before))) {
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
     * @throws IllegalArgumentException When the copies cannot be joined
     */
    public ArmoredKey over(final String stored) {
        return ArmoredKey.copy(stored, this.ring)
            .map(before -> new ArmoredKey(ArmoredKey.join(before, this.ring)))
            .orElse(this);
    }

    /**
     * Whether a key may sign: see {@link #usable()}.
     *
     * @param ring The key
     * @return Whether it may sign
     */
    private static boolean usable(final PGPPublicKeyRing ring) {
        final PGPPublicKey primary = ring.getPublicKey();
        boolean res = false;
        if (!ArmoredKey.revoked(primary)) {
            res = ArmoredKey.signsData(primary);
            final Iterator<PGPPublicKey> iter = ring.getPublicKeys();
            while (!res && iter.hasNext()) {
                final PGPPublicKey key = iter.next();
                res = key.getKeyID() != primary.getKeyID() && ArmoredKey.signs(primary, key);
            }
        }
        return res;
    }

    /**
     * Whether a primary key may sign data: no valid self-signature states
     * key flags, or the newest one that does includes {@code SIGN_DATA}.
     *
     * @param primary Primary key
     * @return Whether it may sign data
     */
    private static boolean signsData(final PGPPublicKey primary) {
        PGPSignature newest = null;
        final Iterator<PGPSignature> direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY);
        while (direct.hasNext()) {
            final PGPSignature sig = direct.next();
            if (ArmoredKey.flagged(sig, primary) && ArmoredKey.verifies(sig, primary, null)) {
                newest = ArmoredKey.newer(newest, sig);
            }
        }
        final Iterator<byte[]> ids = primary.getRawUserIDs();
        while (ids.hasNext()) {
            final byte[] id = ids.next();
            final Iterator<PGPSignature> certs = primary.getSignaturesForID(id);
            while (certs.hasNext()) {
                final PGPSignature sig = certs.next();
                if (PGPSignature.isCertification(sig.getSignatureType())
                    && ArmoredKey.flagged(sig, primary) && ArmoredKey.certifies(sig, id, primary)) {
                    newest = ArmoredKey.newer(newest, sig);
                }
            }
        }
        return newest == null
            || (newest.getHashedSubPackets().getKeyFlags() & KeyFlags.SIGN_DATA) != 0;
    }

    /**
     * Whether a signature is made by a primary key and states key flags.
     *
     * @param sig Signature
     * @param primary Primary key
     * @return Whether it is a self-signature with key flags
     */
    private static boolean flagged(final PGPSignature sig, final PGPPublicKey primary) {
        final PGPSignatureSubpacketVector hashed = sig.getHashedSubPackets();
        return sig.getKeyID() == primary.getKeyID()
            && hashed != null && hashed.hasSubpacket(SignatureSubpacketTags.KEY_FLAGS);
    }

    /**
     * The newer of two signatures.
     *
     * @param known Newest signature so far, or null
     * @param sig Another signature
     * @return The newer one
     */
    private static PGPSignature newer(final PGPSignature known, final PGPSignature sig) {
        final PGPSignature res;
        if (known == null || sig.getCreationTime().after(known.getCreationTime())) {
            res = sig;
        } else {
            res = known;
        }
        return res;
    }

    /**
     * Whether a certification of a user id by a primary key verifies.
     *
     * @param sig Certification
     * @param id User id, as stored
     * @param primary Primary key, which made it
     * @return Whether it verifies
     */
    private static boolean certifies(
        final PGPSignature sig, final byte[] id, final PGPPublicKey primary
    ) {
        boolean res;
        try {
            sig.init(new BcPGPContentVerifierBuilderProvider(), primary);
            res = sig.verifyCertification(id, primary);
        } catch (final PGPException | RuntimeException err) {
            res = false;
        }
        return res;
    }

    /**
     * A stored copy of a key.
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
     * revocation of either.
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
     * Whether a primary key revoked itself.
     *
     * @param primary Primary key
     * @return Whether a key revocation verifies against the key
     */
    private static boolean revoked(final PGPPublicKey primary) {
        final Iterator<PGPSignature> sigs = primary.getSignaturesOfType(PGPSignature.KEY_REVOCATION);
        boolean res = false;
        while (!res && sigs.hasNext()) {
            res = ArmoredKey.verifies(sigs.next(), primary, null);
        }
        return res;
    }

    /**
     * Whether a subkey is bound by its primary key for signing and not
     * revoked by it.
     *
     * @param primary Primary key
     * @param subkey Subkey
     * @return Whether the subkey may verify signatures
     */
    private static boolean signs(final PGPPublicKey primary, final PGPPublicKey subkey) {
        final Iterator<PGPSignature> revocations =
            subkey.getSignaturesOfType(PGPSignature.SUBKEY_REVOCATION);
        while (revocations.hasNext()) {
            if (ArmoredKey.verifies(revocations.next(), primary, subkey)) {
                return false;
            }
        }
        PGPSignature binding = null;
        final Iterator<PGPSignature> bindings =
            subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
        while (bindings.hasNext()) {
            final PGPSignature sig = bindings.next();
            if (ArmoredKey.verifies(sig, primary, subkey)
                && (binding == null || sig.getCreationTime().after(binding.getCreationTime()))) {
                binding = sig;
            }
        }
        final boolean res;
        if (binding == null) {
            res = false;
        } else {
            final PGPSignatureSubpacketVector hashed = binding.getHashedSubPackets();
            res = hashed == null || !hashed.hasSubpacket(SignatureSubpacketTags.KEY_FLAGS)
                || (hashed.getKeyFlags() & KeyFlags.SIGN_DATA) != 0;
        }
        return res;
    }

    /**
     * Whether a certification by a primary key verifies.
     *
     * @param sig Certification
     * @param primary Primary key, which made it
     * @param subkey Subkey it certifies, or null for the primary key itself
     * @return Whether it verifies
     */
    private static boolean verifies(
        final PGPSignature sig, final PGPPublicKey primary, final PGPPublicKey subkey
    ) {
        boolean res;
        try {
            sig.init(new BcPGPContentVerifierBuilderProvider(), primary);
            if (subkey == null) {
                res = sig.verifyCertification(primary);
            } else {
                res = sig.verifyCertification(primary, subkey);
            }
        } catch (final PGPException | RuntimeException err) {
            res = false;
        }
        return res;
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
