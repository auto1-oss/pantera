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
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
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
 * key ids, and detached signatures made with it. A key generated with
 * {@link #withSigningSubkey(String)} signs with its subkey, as publishers do;
 * its primary key only certifies.
 *
 * @since 2.2.21
 */
public final class TestPgpKeys {

    /**
     * The whole key, secret parts included.
     */
    private final PGPSecretKeyRing secret;

    /**
     * The key that signs: the primary key, or the signing subkey.
     */
    private final PGPSecretKey signer;

    /**
     * Ctor.
     *
     * @param secret The whole key
     * @param signer The key that signs
     */
    private TestPgpKeys(final PGPSecretKeyRing secret, final PGPSecretKey signer) {
        this.secret = secret;
        this.signer = signer;
    }

    /**
     * A key whose primary key signs.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys generate(final String user) {
        return TestPgpKeys.create(user, false);
    }

    /**
     * A key whose primary key only certifies and whose subkey signs.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys withSigningSubkey(final String user) {
        return TestPgpKeys.create(user, true);
    }

    /**
     * The public key, ASCII-armored.
     *
     * @return Armored public key block
     */
    public byte[] armored() {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            this.publicRing().encode(armor);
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
        return this.secret.getPublicKey().getKeyID();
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
     * Sign data with the key that signs.
     *
     * @param data Data
     * @return ASCII-armored detached signature
     */
    public byte[] sign(final byte[] data) {
        try {
            final PGPPrivateKey key = this.signer.extractPrivateKey(
                new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider())
                    .build(new char[0])
            );
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    this.signer.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256
                )
            );
            gen.init(PGPSignature.BINARY_DOCUMENT, key);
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
     * The public parts of the key.
     *
     * @return Public key ring
     */
    private PGPPublicKeyRing publicRing() {
        final Iterator<PGPPublicKey> keys = this.secret.getPublicKeys();
        final List<PGPPublicKey> all = new ArrayList<>(2);
        while (keys.hasNext()) {
            all.add(keys.next());
        }
        return new PGPPublicKeyRing(all);
    }

    /**
     * Generate a key.
     *
     * @param user User id
     * @param subkey Whether a subkey signs
     * @return New key
     */
    private static TestPgpKeys create(final String user, final boolean subkey) {
        try {
            final PGPKeyPair primary = TestPgpKeys.pair();
            final PGPSignatureSubpacketGenerator flags = new PGPSignatureSubpacketGenerator();
            if (subkey) {
                flags.setKeyFlags(false, KeyFlags.CERTIFY_OTHER);
            } else {
                flags.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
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
            if (subkey) {
                final PGPSignatureSubpacketGenerator sub = new PGPSignatureSubpacketGenerator();
                sub.setKeyFlags(false, KeyFlags.SIGN_DATA);
                gen.addSubKey(TestPgpKeys.pair(), sub.generate(), null);
            }
            final PGPSecretKeyRing ring = gen.generateSecretKeyRing();
            PGPSecretKey signer = ring.getSecretKey();
            final Iterator<PGPSecretKey> keys = ring.getSecretKeys();
            while (keys.hasNext()) {
                final PGPSecretKey key = keys.next();
                if (!key.isMasterKey()) {
                    signer = key;
                }
            }
            return new TestPgpKeys(ring, signer);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A new RSA key pair.
     *
     * @return Key pair
     * @throws PGPException On a PGP failure
     */
    private static PGPKeyPair pair() throws PGPException {
        final RSAKeyPairGenerator rsa = new RSAKeyPairGenerator();
        rsa.init(
            new RSAKeyGenerationParameters(
                BigInteger.valueOf(0x10001), new SecureRandom(), 2048, 12
            )
        );
        return new BcPGPKeyPair(
            PublicKeyAlgorithmTags.RSA_GENERAL, rsa.generateKeyPair(), new Date()
        );
    }
}
