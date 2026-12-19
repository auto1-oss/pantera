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

import java.util.Iterator;
import java.util.Optional;
import java.util.OptionalLong;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.SignatureSubpacketTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;

/**
 * What a primary key says about itself and its subkeys, counting only the
 * signatures it verifiably made: its self-signatures (a direct-key signature,
 * a certification of one of its user ids), its subkey bindings and its
 * revocations. A signature that names the primary key as issuer but does not
 * verify against it counts for nothing, so nobody without the primary key's
 * private key can extend its expiry, give it a key flag or bind a subkey.
 * Bouncy Castle's {@code getValidSeconds()} and key-flag lookups read
 * signatures without verifying them and are not used.
 *
 * <p>Verifying a signature changes the state of its {@link PGPSignature}
 * object, so two threads must never verify the same one. Use these methods
 * when a key is parsed or indexed, on objects of that one call; never on a
 * key that is cached and shared. What they decide is carried with the
 * indexed key ({@link ArmoredKey.Signer}, {@link KeyringStore#validSeconds(long)}),
 * so checking a data signature needs no self-signature.</p>
 *
 * @since 2.2.21
 */
final class SelfSignatures {

    /**
     * Ctor.
     */
    private SelfSignatures() {
    }

    /**
     * The newest self-signature of a primary key that verifies: a direct-key
     * signature or a certification of one of its user ids.
     *
     * @param primary Primary key
     * @return The newest verified self-signature, if any
     */
    static Optional<PGPSignature> newest(final PGPPublicKey primary) {
        PGPSignature newest = null;
        final Iterator<PGPSignature> direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY);
        while (direct.hasNext()) {
            final PGPSignature sig = direct.next();
            if (SelfSignatures.verifies(sig, primary, null)) {
                newest = SelfSignatures.newer(newest, sig);
            }
        }
        final Iterator<byte[]> ids = primary.getRawUserIDs();
        while (ids.hasNext()) {
            final byte[] id = ids.next();
            final Iterator<PGPSignature> certs = primary.getSignaturesForID(id);
            while (certs != null && certs.hasNext()) {
                final PGPSignature sig = certs.next();
                if (PGPSignature.isCertification(sig.getSignatureType())
                    && SelfSignatures.certifies(sig, id, primary)) {
                    newest = SelfSignatures.newer(newest, sig);
                }
            }
        }
        return Optional.ofNullable(newest);
    }

    /**
     * The newest binding of a subkey by a primary key that verifies.
     *
     * @param primary Primary key
     * @param subkey Subkey
     * @return The newest verified binding, if any
     */
    static Optional<PGPSignature> binding(final PGPPublicKey primary, final PGPPublicKey subkey) {
        PGPSignature newest = null;
        final Iterator<PGPSignature> bindings =
            subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
        while (bindings.hasNext()) {
            final PGPSignature sig = bindings.next();
            if (SelfSignatures.verifies(sig, primary, subkey)) {
                newest = SelfSignatures.newer(newest, sig);
            }
        }
        return Optional.ofNullable(newest);
    }

    /**
     * How long a key is valid after its creation, as its primary key
     * verifiably said: the expiry of the primary key's newest verified
     * self-signature for the primary key; for a subkey, the expiry of its
     * newest verified binding, cut at the primary key's own expiry
     * ({@link #within}). Neither key flags nor revocations are looked at.
     *
     * @param primary Primary key
     * @param key The primary key or one of its subkeys
     * @return Seconds, zero for ever; empty when the primary key has no
     *  verified self-signature, the subkey no verified binding, or the
     *  primary key expired before the subkey was made: such a key verifies
     *  nothing
     */
    static OptionalLong validity(final PGPPublicKey primary, final PGPPublicKey key) {
        OptionalLong res = OptionalLong.empty();
        final Optional<PGPSignature> self = SelfSignatures.newest(primary);
        if (self.isPresent()) {
            final long valid = SelfSignatures.validSeconds(self.get());
            if (key.getKeyID() == primary.getKeyID()) {
                res = OptionalLong.of(valid);
            } else {
                final Optional<PGPSignature> binding = SelfSignatures.binding(primary, key);
                if (binding.isPresent()) {
                    res = SelfSignatures.within(
                        primary, valid, key, SelfSignatures.validSeconds(binding.get())
                    );
                }
            }
        }
        return res;
    }

    /**
     * How long a subkey is valid after its creation, given its binding and
     * its primary key's validity. A subkey is valid only while its primary
     * key is: GnuPG ({@code merge_selfsigs} in {@code g10/getkey.c}) marks
     * every subkey of an expired primary key expired, with the primary key's
     * expiry when the subkey's own is later or never. So the subkey expires
     * when the first of the two expires.
     *
     * @param primary Primary key
     * @param valid How long the primary key is valid after its creation, as
     *  its newest verified self-signature says; zero for ever
     * @param subkey Subkey
     * @param own How long the subkey is valid after its creation, as its
     *  newest verified binding says; zero for ever
     * @return Seconds after the subkey's creation, zero for ever; empty when
     *  the primary key expires no later than the second the subkey was
     *  made: such a subkey verifies nothing
     */
    static OptionalLong within(
        final PGPPublicKey primary, final long valid, final PGPPublicKey subkey, final long own
    ) {
        final OptionalLong res;
        if (valid == 0L) {
            res = OptionalLong.of(own);
        } else {
            final long left = primary.getCreationTime().getTime() / 1000L + valid
                - subkey.getCreationTime().getTime() / 1000L;
            if (left <= 0L) {
                res = OptionalLong.empty();
            } else if (own == 0L || own > left) {
                res = OptionalLong.of(left);
            } else {
                res = OptionalLong.of(own);
            }
        }
        return res;
    }

    /**
     * Whether a primary key revoked itself: a key revocation that verifies.
     *
     * @param primary Primary key
     * @return Whether it is revoked
     */
    static boolean revoked(final PGPPublicKey primary) {
        final Iterator<PGPSignature> sigs = primary.getSignaturesOfType(PGPSignature.KEY_REVOCATION);
        boolean res = false;
        while (!res && sigs.hasNext()) {
            res = SelfSignatures.verifies(sigs.next(), primary, null);
        }
        return res;
    }

    /**
     * Whether a primary key revoked a subkey: a subkey revocation that
     * verifies.
     *
     * @param primary Primary key
     * @param subkey Subkey
     * @return Whether it is revoked
     */
    static boolean revoked(final PGPPublicKey primary, final PGPPublicKey subkey) {
        final Iterator<PGPSignature> sigs =
            subkey.getSignaturesOfType(PGPSignature.SUBKEY_REVOCATION);
        boolean res = false;
        while (!res && sigs.hasNext()) {
            res = SelfSignatures.verifies(sigs.next(), primary, subkey);
        }
        return res;
    }

    /**
     * Whether a self-signature or binding lets its key sign data: it states
     * no key flags, or its key flags include {@code SIGN_DATA}.
     *
     * @param sig Verified self-signature or binding
     * @return Whether the key may sign data
     */
    static boolean signs(final PGPSignature sig) {
        final PGPSignatureSubpacketVector hashed = sig.getHashedSubPackets();
        return hashed == null || !hashed.hasSubpacket(SignatureSubpacketTags.KEY_FLAGS)
            || (hashed.getKeyFlags() & KeyFlags.SIGN_DATA) != 0;
    }

    /**
     * Whether a key's algorithm can make signatures at all. A binding with no
     * key flags lets its subkey sign ({@link #signs}), but an old encryption
     * subkey (ElGamal, ECDH, X25519, RSA encrypt-only) is often bound so: it
     * is no signing key and needs no back-signature.
     *
     * @param key Public key
     * @return Whether the algorithm signs: RSA, DSA, ECDSA or EdDSA
     */
    static boolean canSign(final PGPPublicKey key) {
        final int alg = key.getAlgorithm();
        return alg == PublicKeyAlgorithmTags.RSA_GENERAL
            || alg == PublicKeyAlgorithmTags.RSA_SIGN
            || alg == PublicKeyAlgorithmTags.DSA
            || alg == PublicKeyAlgorithmTags.ECDSA
            || alg == PublicKeyAlgorithmTags.EDDSA_LEGACY
            || alg == PublicKeyAlgorithmTags.Ed25519
            || alg == PublicKeyAlgorithmTags.Ed448;
    }

    /**
     * Whether a binding of a subkey carries the subkey's back-signature: an
     * embedded signature (subpacket 32) of type {@code 0x19}, a primary key
     * binding signature, that verifies as made by the subkey over the
     * primary key and the subkey (RFC 4880 5.2.1 and 5.2.3.26; RFC 9580
     * keeps the rule). A subkey that may sign is used only with one: a
     * binding alone is made by the primary key, so anyone can bind another
     * key's public signing subkey to a primary key of their own, and only
     * the subkey's own back-signature says it belongs there. Either area of
     * the binding counts: GnuPG writes the back-signature unhashed, and only
     * the subkey can make one that verifies.
     *
     * @param binding Verified binding of the subkey by the primary key
     * @param primary Primary key
     * @param subkey Subkey
     * @return Whether a back-signature of the subkey verifies
     */
    static boolean crossCertified(
        final PGPSignature binding, final PGPPublicKey primary, final PGPPublicKey subkey
    ) {
        return SelfSignatures.backSigned(binding.getHashedSubPackets(), primary, subkey)
            || SelfSignatures.backSigned(binding.getUnhashedSubPackets(), primary, subkey);
    }

    /**
     * How long a self-signature or binding says its key is valid after the
     * key's creation.
     *
     * @param sig Verified self-signature or binding
     * @return Seconds, zero when it states no expiry (valid for ever)
     */
    static long validSeconds(final PGPSignature sig) {
        final PGPSignatureSubpacketVector hashed = sig.getHashedSubPackets();
        final long res;
        if (hashed == null || !hashed.hasSubpacket(SignatureSubpacketTags.KEY_EXPIRE_TIME)) {
            res = 0L;
        } else {
            res = hashed.getKeyExpirationTime();
        }
        return res;
    }

    /**
     * Whether a signature over a key, made by a primary key, verifies: a
     * direct-key signature or revocation of the primary key, or a binding or
     * revocation of a subkey.
     *
     * @param sig Signature
     * @param primary Primary key, which must have made it
     * @param subkey Subkey it is about, or null for the primary key itself
     * @return Whether it verifies
     */
    static boolean verifies(
        final PGPSignature sig, final PGPPublicKey primary, final PGPPublicKey subkey
    ) {
        boolean res = false;
        if (sig.getKeyID() == primary.getKeyID()) {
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
        }
        return res;
    }

    /**
     * Whether a certification of a user id, made by the primary key that
     * holds it, verifies.
     *
     * @param sig Certification
     * @param id User id, as stored
     * @param primary Primary key, which must have made it
     * @return Whether it verifies
     */
    static boolean certifies(final PGPSignature sig, final byte[] id, final PGPPublicKey primary) {
        boolean res = false;
        if (sig.getKeyID() == primary.getKeyID()) {
            try {
                sig.init(new BcPGPContentVerifierBuilderProvider(), primary);
                res = sig.verifyCertification(id, primary);
            } catch (final PGPException | RuntimeException err) {
                res = false;
            }
        }
        return res;
    }

    /**
     * Whether one area of a binding embeds a back-signature of the subkey
     * that verifies.
     *
     * @param area Hashed or unhashed subpackets of the binding, or null
     * @param primary Primary key
     * @param subkey Subkey, which must have made the back-signature
     * @return Whether one verifies
     */
    private static boolean backSigned(
        final PGPSignatureSubpacketVector area, final PGPPublicKey primary,
        final PGPPublicKey subkey
    ) {
        PGPSignatureList embedded = null;
        if (area != null) {
            try {
                embedded = area.getEmbeddedSignatures();
            } catch (final PGPException | RuntimeException err) {
                embedded = null;
            }
        }
        boolean res = false;
        if (embedded != null) {
            for (final PGPSignature back : embedded) {
                if (!res && back.getSignatureType() == PGPSignature.PRIMARYKEY_BINDING) {
                    try {
                        back.init(new BcPGPContentVerifierBuilderProvider(), subkey);
                        res = back.verifyCertification(primary, subkey);
                    } catch (final PGPException | RuntimeException err) {
                        res = false;
                    }
                }
            }
        }
        return res;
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
}
