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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.BCPGOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import org.bouncycastle.openpgp.PGPEncryptedData;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.operator.bc.BcPBESecretKeyDecryptorBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPBESecretKeyEncryptorBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider;
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair;

/**
 * A throwaway OpenPGP key generated for a test: its armored public key, its
 * key ids, and detached signatures made with it. A key with a subkey signs
 * with the subkey, as publishers do; its primary key only certifies. The
 * subkey can be made unfit to sign in the ways a published key can be.
 *
 * @since 2.2.21
 */
public final class TestPgpKeys {

    /**
     * The subkey of a key.
     */
    public enum Subkey {
        /**
         * No subkey: the primary key signs.
         */
        NONE,

        /**
         * A signing subkey bound by the primary key.
         */
        SIGNING,

        /**
         * A signing subkey the primary key revoked.
         */
        REVOKED,

        /**
         * A subkey whose binding signature was made by another key, not by
         * the primary key.
         */
        UNBOUND,

        /**
         * A subkey bound for encryption only.
         */
        ENCRYPTION
    }

    /**
     * The public key as published.
     */
    private final PGPPublicKeyRing published;

    /**
     * The key that signs: the primary key, or the subkey.
     */
    private final PGPSecretKey signer;

    /**
     * Ctor.
     *
     * @param published The public key as published
     * @param signer The key that signs
     */
    private TestPgpKeys(final PGPPublicKeyRing published, final PGPSecretKey signer) {
        this.published = published;
        this.signer = signer;
    }

    /**
     * A key whose primary key signs.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys generate(final String user) {
        return TestPgpKeys.create(user, Subkey.NONE, false, Instant.now(), Duration.ZERO);
    }

    /**
     * A key whose primary key only certifies and whose subkey signs.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys withSigningSubkey(final String user) {
        return TestPgpKeys.withSubkey(user, Subkey.SIGNING);
    }

    /**
     * A key with a subkey of a kind; the subkey makes its signatures.
     *
     * @param user User id
     * @param kind Kind of subkey
     * @return New key
     */
    public static TestPgpKeys withSubkey(final String user, final Subkey kind) {
        return TestPgpKeys.create(user, kind, false, Instant.now(), Duration.ZERO);
    }

    /**
     * A key with a signing subkey whose primary key is revoked.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys withRevokedPrimary(final String user) {
        return TestPgpKeys.create(user, Subkey.SIGNING, true, Instant.now(), Duration.ZERO);
    }

    /**
     * A key created at a time with a signing subkey that expires.
     *
     * @param user User id
     * @param created When the key and its subkey were created
     * @param valid How long the subkey is valid after its creation
     * @return New key
     */
    public static TestPgpKeys withExpiringSubkey(
        final String user, final Instant created, final Duration valid
    ) {
        return TestPgpKeys.create(user, Subkey.SIGNING, false, created, valid);
    }

    /**
     * The public key, ASCII-armored.
     *
     * @return Armored public key block
     */
    public byte[] armored() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            this.published.encode(armor);
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return bytes.toByteArray();
    }

    /**
     * Key id of the primary key.
     *
     * @return Long key id
     */
    public long keyId() {
        return this.published.getPublicKey().getKeyID();
    }

    /**
     * Key id of the primary key as 16 upper-case hex digits.
     *
     * @return Hex key id
     */
    public String keyIdHex() {
        return String.format(Locale.ROOT, "%016X", this.keyId());
    }

    /**
     * Key id of the key that signs.
     *
     * @return Long key id
     */
    public long signingKeyId() {
        return this.signer.getKeyID();
    }

    /**
     * Sign data with the key that signs, now.
     *
     * @param data Data
     * @return ASCII-armored detached signature
     */
    public byte[] sign(final byte[] data) {
        return this.sign(data, Instant.now());
    }

    /**
     * Sign data with the key that signs, with a creation time.
     *
     * @param data Data
     * @param when Creation time of the signature
     * @return ASCII-armored detached signature
     */
    public byte[] sign(final byte[] data, final Instant when) {
        try {
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    this.signer.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256
                )
            );
            gen.init(PGPSignature.BINARY_DOCUMENT, TestPgpKeys.privateOf(this.signer));
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setSignatureCreationTime(false, Date.from(when));
            gen.setHashedSubpackets(hashed.generate());
            gen.update(data);
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes);
                BCPGOutputStream out = new BCPGOutputStream(armor)) {
                gen.generate().encode(out);
            }
            return bytes.toByteArray();
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }

    /**
     * Generate a key.
     *
     * @param user User id
     * @param kind Kind of subkey
     * @param revoked Whether the primary key is revoked
     * @param created When the keys were created
     * @param valid How long the subkey is valid, zero for ever
     * @return New key
     */
    private static TestPgpKeys create(
        final String user, final Subkey kind, final boolean revoked, final Instant created,
        final Duration valid
    ) {
        try {
            final Date date = Date.from(created);
            final PGPKeyPair primary = TestPgpKeys.pair(date);
            final PGPSignatureSubpacketGenerator flags = new PGPSignatureSubpacketGenerator();
            flags.setSignatureCreationTime(false, date);
            if (kind == Subkey.NONE) {
                flags.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
            } else {
                flags.setKeyFlags(false, KeyFlags.CERTIFY_OTHER);
            }
            final PGPKeyRingGenerator gen = new PGPKeyRingGenerator(
                PGPSignature.POSITIVE_CERTIFICATION, primary, user,
                new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1),
                flags.generate(), null,
                new BcPGPContentSignerBuilder(
                    primary.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256
                ),
                new BcPBESecretKeyEncryptorBuilder(
                    PGPEncryptedData.AES_256,
                    new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA256)
                ).build(new char[0])
            );
            PGPKeyPair sub = null;
            if (kind != Subkey.NONE) {
                sub = TestPgpKeys.pair(date);
                final PGPSignatureSubpacketGenerator subflags = new PGPSignatureSubpacketGenerator();
                subflags.setSignatureCreationTime(false, date);
                if (kind == Subkey.ENCRYPTION) {
                    subflags.setKeyFlags(
                        false, KeyFlags.ENCRYPT_COMMS | KeyFlags.ENCRYPT_STORAGE
                    );
                } else {
                    subflags.setKeyFlags(false, KeyFlags.SIGN_DATA);
                }
                if (!valid.isZero()) {
                    subflags.setKeyExpirationTime(false, valid.getSeconds());
                }
                gen.addSubKey(sub, subflags.generate(), null);
            }
            final PGPSecretKeyRing secret = gen.generateSecretKeyRing();
            PGPPublicKeyRing published = gen.generatePublicKeyRing();
            final PGPPublicKey master = published.getPublicKey();
            final PGPPrivateKey owner = TestPgpKeys.privateOf(secret.getSecretKey());
            PGPSecretKey signer = secret.getSecretKey();
            if (sub != null) {
                signer = secret.getSecretKey(sub.getKeyID());
                final PGPPublicKey subkey = published.getPublicKey(sub.getKeyID());
                if (kind == Subkey.REVOKED) {
                    published = PGPPublicKeyRing.insertPublicKey(
                        published,
                        PGPPublicKey.addCertification(
                            subkey,
                            TestPgpKeys.certify(
                                PGPSignature.SUBKEY_REVOCATION, owner, master, subkey, 0
                            )
                        )
                    );
                } else if (kind == Subkey.UNBOUND) {
                    PGPPublicKey bare = subkey;
                    final Iterator<PGPSignature> bindings =
                        subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
                    while (bindings.hasNext()) {
                        bare = PGPPublicKey.removeCertification(bare, bindings.next());
                    }
                    final PGPKeyPair stranger = TestPgpKeys.pair(date);
                    published = PGPPublicKeyRing.insertPublicKey(
                        published,
                        PGPPublicKey.addCertification(
                            bare,
                            TestPgpKeys.certify(
                                PGPSignature.SUBKEY_BINDING, stranger.getPrivateKey(),
                                master, bare, KeyFlags.SIGN_DATA
                            )
                        )
                    );
                }
            }
            if (revoked) {
                published = PGPPublicKeyRing.insertPublicKey(
                    published,
                    PGPPublicKey.addCertification(
                        master,
                        TestPgpKeys.certify(PGPSignature.KEY_REVOCATION, owner, master, null, 0)
                    )
                );
            }
            return new TestPgpKeys(published, signer);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A certification by a key: a binding or revocation of a subkey, or a
     * revocation of a primary key.
     *
     * @param type Signature type
     * @param key Private key that certifies
     * @param master Primary key
     * @param subkey Subkey, or null to certify the primary key
     * @param flags Key flags to state, or 0 for none
     * @return The certification
     * @throws PGPException On a PGP failure
     */
    private static PGPSignature certify(
        final int type, final PGPPrivateKey key, final PGPPublicKey master,
        final PGPPublicKey subkey, final int flags
    ) throws PGPException {
        final PGPSignatureGenerator gen = new PGPSignatureGenerator(
            new BcPGPContentSignerBuilder(
                PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
            )
        );
        gen.init(type, key);
        if (flags != 0) {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, flags);
            gen.setHashedSubpackets(hashed.generate());
        }
        final PGPSignature res;
        if (subkey == null) {
            res = gen.generateCertification(master);
        } else {
            res = gen.generateCertification(master, subkey);
        }
        return res;
    }

    /**
     * The private part of a secret key without a passphrase.
     *
     * @param key Secret key
     * @return Private key
     * @throws PGPException On a PGP failure
     */
    private static PGPPrivateKey privateOf(final PGPSecretKey key) throws PGPException {
        return key.extractPrivateKey(
            new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider())
                .build(new char[0])
        );
    }

    /**
     * A new RSA key pair.
     *
     * @param created Creation time of the key
     * @return Key pair
     * @throws PGPException On a PGP failure
     */
    private static PGPKeyPair pair(final Date created) throws PGPException {
        final RSAKeyPairGenerator rsa = new RSAKeyPairGenerator();
        rsa.init(
            new RSAKeyGenerationParameters(
                BigInteger.valueOf(0x10001), new SecureRandom(), 2048, 12
            )
        );
        return new BcPGPKeyPair(PublicKeyAlgorithmTags.RSA_GENERAL, rsa.generateKeyPair(), created);
    }
}
