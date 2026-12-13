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
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
 * armored again from what was parsed.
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
