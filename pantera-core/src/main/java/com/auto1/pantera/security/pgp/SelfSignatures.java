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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.SignatureSubpacketTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.bcpg.sig.RevocationKey;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;

/**
 * What a primary key says about itself and its subkeys, counting only the
 * signatures it verifiably made: its self-signatures (a direct-key signature,
 * a certification or a revocation of one of its user ids), its subkey
 * bindings and its revocations. A signature that names the primary key as
 * issuer but does not verify against it counts for nothing, so nobody
 * without the primary key's private key can extend its expiry, give it a key
 * flag or bind a subkey.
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
     * Bit of the class of a revocation-key subpacket that must be set.
     */
    private static final int REVOKER_CLASS = 0x80;

    /**
     * Length of a v4 fingerprint in bytes.
     */
    private static final int V4_FINGERPRINT = 20;

    /**
     * Length of a v6 fingerprint in bytes.
     */
    private static final int V6_FINGERPRINT = 32;

    /**
     * Ctor.
     */
    private SelfSignatures() {
    }

    /**
     * What a primary key fit for verification says about itself.
     *
     * @param signs Whether it may sign data
     * @param validSeconds How long it is valid after its creation, zero for
     *  ever
     */
    record Self(boolean signs, long validSeconds) {
    }

    /**
     * What a primary key says about itself, when it is fit for verification
     * at all: when it has a valid user id, one it certified (a certification
     * that verifies) and did not revoke since. A user id is revoked when its
     * newest verified self-signature is a certification revocation (type
     * {@code 0x30}); a certification made after the revocation makes it
     * valid again, as in GnuPG ({@code merge_selfsigs_main} in
     * {@code g10/getkey.c}), and on equal times the revocation wins. A primary
     * key without a valid user id, or with no user id but a direct-key
     * signature, is not fit: GnuPG imports no key without a self-signed user
     * id ({@code key ...: no valid user IDs}), and Pantera also refuses a key
     * whose every user id is revoked.
     *
     * <p>The key flags and the expiry come from the newest verified
     * self-signature that is a direct-key signature or a certification of a
     * valid user id: GnuPG ignores the certification of a revoked user id. A
     * newer certification of a revoked user id can still narrow them (no
     * {@code SIGN_DATA}, an earlier expiry), never widen them: Pantera read
     * such certifications before it kept user id revocations, and a key it
     * refused then stays refused.</p>
     *
     * @param primary Primary key
     * @return What it says; empty when it is not fit for verification
     */
    static Optional<Self> self(final PGPPublicKey primary) {
        PGPSignature any = null;
        PGPSignature live = null;
        final Iterator<PGPSignature> direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY);
        while (direct.hasNext()) {
            final PGPSignature sig = direct.next();
            if (SelfSignatures.verifies(sig, primary, null)) {
                any = SelfSignatures.newer(any, sig);
                live = SelfSignatures.newer(live, sig);
            }
        }
        boolean named = false;
        final Iterator<byte[]> ids = primary.getRawUserIDs();
        while (ids.hasNext()) {
            final byte[] id = ids.next();
            PGPSignature cert = null;
            PGPSignature withdrawn = null;
            final Iterator<PGPSignature> sigs = primary.getSignaturesForID(id);
            while (sigs != null && sigs.hasNext()) {
                final PGPSignature sig = sigs.next();
                final int type = sig.getSignatureType();
                if (PGPSignature.isCertification(type)
                    && SelfSignatures.certifies(sig, id, primary)) {
                    cert = SelfSignatures.newer(cert, sig);
                } else if (type == PGPSignature.CERTIFICATION_REVOCATION
                    && SelfSignatures.certifies(sig, id, primary)) {
                    withdrawn = SelfSignatures.newer(withdrawn, sig);
                }
            }
            if (cert != null) {
                any = SelfSignatures.newer(any, cert);
                if (withdrawn == null
                    || cert.getCreationTime().after(withdrawn.getCreationTime())) {
                    named = true;
                    live = SelfSignatures.newer(live, cert);
                }
            }
        }
        final Optional<Self> res;
        if (named) {
            res = Optional.of(
                new Self(
                    SelfSignatures.signs(any) && SelfSignatures.signs(live),
                    SelfSignatures.earlier(
                        SelfSignatures.validSeconds(any), SelfSignatures.validSeconds(live)
                    )
                )
            );
        } else {
            res = Optional.empty();
        }
        return res;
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
     * verifiably said: the primary key's own expiry ({@link #self}) for the
     * primary key; for a subkey, the expiry of its newest verified binding,
     * cut at the primary key's own expiry ({@link #within}). Neither key
     * flags nor key revocations are looked at.
     *
     * @param primary Primary key
     * @param key The primary key or one of its subkeys
     * @return Seconds, zero for ever; empty when the primary key is not fit
     *  for verification ({@link #self}), the subkey has no verified binding,
     *  or the primary key expired before the subkey was made: such a key
     *  verifies nothing
     */
    static OptionalLong validity(final PGPPublicKey primary, final PGPPublicKey key) {
        OptionalLong res = OptionalLong.empty();
        final Optional<Self> self = SelfSignatures.self(primary);
        if (self.isPresent()) {
            final long valid = self.get().validSeconds();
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
     * @param valid How long the primary key is valid after its creation
     *  ({@link #self}); zero for ever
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
     * The fingerprints of the designated revokers of a primary key: the keys
     * it named in a revocation-key subpacket of a direct-key self-signature
     * that verifies, as GnuPG reads them ({@code parse_revkeys} and
     * {@code merge_selfsigs_main}): from the hashed area of every such
     * signature, not only the newest, with bit {@code 0x80} of the class
     * set and a fingerprint of 20 or 32 bytes.
     *
     * @param primary Primary key
     * @return Fingerprints, in the order the key names them
     */
    static List<byte[]> revokers(final PGPPublicKey primary) {
        final List<byte[]> res = new ArrayList<>(1);
        final Iterator<PGPSignature> direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY);
        while (direct.hasNext()) {
            final PGPSignature sig = direct.next();
            final PGPSignatureSubpacketVector hashed = sig.getHashedSubPackets();
            if (hashed != null && hashed.getRevocationKeys().length > 0
                && SelfSignatures.verifies(sig, primary, null)) {
                for (final RevocationKey named : hashed.getRevocationKeys()) {
                    final byte[] fpr = named.getFingerprint();
                    if ((named.getSignatureClass() & SelfSignatures.REVOKER_CLASS) != 0
                        && (fpr.length == SelfSignatures.V4_FINGERPRINT
                        || fpr.length == SelfSignatures.V6_FINGERPRINT)) {
                        res.add(fpr);
                    }
                }
            }
        }
        return res;
    }

    /**
     * The 64-bit key id a fingerprint stands for: the last eight bytes of a
     * v4 fingerprint, the first eight of a v6 one.
     *
     * @param fingerprint Fingerprint of 20 or 32 bytes
     * @return Key id
     */
    static long keyId(final byte[] fingerprint) {
        final int from;
        if (fingerprint.length == SelfSignatures.V4_FINGERPRINT) {
            from = fingerprint.length - Long.BYTES;
        } else {
            from = 0;
        }
        long res = 0L;
        for (int idx = from; idx < from + Long.BYTES; idx += 1) {
            res = res << Byte.SIZE | fingerprint[idx] & 0xFFL;
        }
        return res;
    }

    /**
     * Whether a key is valid enough, in GnuPG's sense, for a signature it
     * made to count: a primary key with a direct-key self-signature or a
     * self-signature over one of its user ids (a certification or a
     * revocation) that verifies; a subkey whose primary key is such a key,
     * with a binding that verifies and carries the subkey's back-signature.
     * Neither revocations nor expiry of the key are looked at: GnuPG counts
     * a revocation that a revoked or expired designated revoker made
     * ({@code check_revocation_keys} in {@code g10/sig-check.c}).
     *
     * @param primary Primary key of the key
     * @param key The primary key or one of its subkeys
     * @return Whether it is valid
     */
    static boolean valid(final PGPPublicKey primary, final PGPPublicKey key) {
        boolean res = SelfSignatures.selfSigned(primary);
        if (res && key.getKeyID() != primary.getKeyID()) {
            final Optional<PGPSignature> binding = SelfSignatures.binding(primary, key);
            res = binding.isPresent()
                && SelfSignatures.crossCertified(binding.get(), primary, key);
        }
        return res;
    }

    /**
     * Whether a primary key carries a self-signature that verifies: a
     * direct-key signature, or a certification or revocation of one of its
     * user ids.
     *
     * @param primary Primary key
     * @return Whether it does
     */
    private static boolean selfSigned(final PGPPublicKey primary) {
        boolean res = false;
        final Iterator<PGPSignature> direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY);
        while (!res && direct.hasNext()) {
            res = SelfSignatures.verifies(direct.next(), primary, null);
        }
        final Iterator<byte[]> ids = primary.getRawUserIDs();
        while (!res && ids.hasNext()) {
            final byte[] id = ids.next();
            final Iterator<PGPSignature> sigs = primary.getSignaturesForID(id);
            while (!res && sigs != null && sigs.hasNext()) {
                final PGPSignature sig = sigs.next();
                final int type = sig.getSignatureType();
                res = (PGPSignature.isCertification(type)
                    || type == PGPSignature.CERTIFICATION_REVOCATION)
                    && SelfSignatures.certifies(sig, id, primary);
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
     * The earlier of two expiries, each in seconds after a key's creation.
     *
     * @param one Expiry, zero for never
     * @param other Expiry, zero for never
     * @return The earlier one, zero when neither expires
     */
    private static long earlier(final long one, final long other) {
        final long res;
        if (one == 0L) {
            res = other;
        } else if (other == 0L) {
            res = one;
        } else {
            res = Math.min(one, other);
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
