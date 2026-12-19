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
import java.util.Arrays;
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
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters;
import org.bouncycastle.openpgp.PGPEncryptedData;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.operator.bc.BcPBESecretKeyEncryptorBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider;
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair;

/**
 * A throwaway OpenPGP key generated for a test: its armored public key, its
 * key ids, and detached signatures made with it. A key with a subkey signs
 * with the subkey, as publishers do. The primary key of a key with a signing
 * subkey only certifies; the primary key of a key whose subkey is unfit to
 * sign (revoked, bound by another key, or for encryption) may sign too, so
 * that the key is usable and pinned, but its signatures are still made with
 * the subkey. A key can be published again the ways a publisher does: with a
 * later expiry, a new subkey, a revocation or more user ids; and the ways
 * someone without its private key can tamper with it: certifications made by
 * another key, some of them under the primary key's id.
 *
 * <p>Every binding of a subkey that may sign carries the subkey's
 * back-signature, an embedded primary key binding signature (type
 * {@code 0x19}) made by the subkey, as GnuPG writes it; a subkey for
 * encryption only has none, as with GnuPG. The bindings made when a key is
 * generated carry it in the hashed area (Bouncy Castle's key ring
 * generator), a binding made again ({@link #extended(Duration)}) in the
 * unhashed area (GnuPG). The one key bound without its subkey's
 * back-signature is the crafted key of {@link #withSubkeyOf(TestPgpKeys)}:
 * nobody without the other key's private subkey can make one.</p>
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
     * The primary key, with its private part.
     */
    private final PGPKeyPair master;

    /**
     * The private part of the key that signs: the primary key, or a subkey.
     */
    private final PGPPrivateKey signer;

    /**
     * Ctor.
     *
     * @param published The public key as published
     * @param master The primary key
     * @param signer The key that signs
     */
    private TestPgpKeys(
        final PGPPublicKeyRing published, final PGPKeyPair master, final PGPPrivateKey signer
    ) {
        this.published = published;
        this.master = master;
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
     * A key that cannot sign at all: its primary key only certifies and its
     * only subkey is for encryption. Its signatures are made with the
     * encryption subkey.
     *
     * @param user User id
     * @return New key
     */
    public static TestPgpKeys withoutSigningKey(final String user) {
        return TestPgpKeys.create(
            user, Subkey.ENCRYPTION, false, false, Instant.now(), Duration.ZERO
        );
    }

    /**
     * A bare primary key: no user id, no self-signature, no subkey. It signs
     * with the primary key, but its owner never said it may.
     *
     * @return New key
     */
    public static TestPgpKeys withoutSelfSignature() {
        try {
            final PGPKeyPair primary = TestPgpKeys.pair(new Date());
            return new TestPgpKeys(
                new PGPPublicKeyRing(List.of(primary.getPublicKey())),
                primary, primary.getPrivateKey()
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A key created at a time whose primary key signs and expires.
     *
     * @param user User id
     * @param created When the key was created
     * @param valid How long the key is valid after its creation
     * @return New key
     */
    public static TestPgpKeys withExpiringPrimary(
        final String user, final Instant created, final Duration valid
    ) {
        return TestPgpKeys.create(user, Subkey.NONE, true, false, created, valid);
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
     * A key created at a time whose primary key only certifies and expires,
     * with a signing subkey that expires later, or never.
     *
     * @param user User id
     * @param created When the key and its subkey were created
     * @param primary How long the primary key is valid after its creation
     * @param subkey How long the subkey is valid after its creation, zero for
     *  ever
     * @return New key; it signs with the subkey
     */
    public static TestPgpKeys withSubkeyOutlivingPrimary(
        final String user, final Instant created, final Duration primary, final Duration subkey
    ) {
        return TestPgpKeys.create(
            user, Subkey.SIGNING, false, false, created, primary, subkey
        );
    }

    /**
     * This key as published again with its signing subkey bound anew, valid
     * for a span after the subkey's creation: how a publisher extends the
     * expiry of a key.
     *
     * @param valid How long the subkey is valid after its creation
     * @return The key as published again; it signs with the same subkey
     */
    public TestPgpKeys extended(final Duration valid) {
        final PGPPublicKey subkey = this.published.getPublicKey(this.signer.getKeyID());
        if (subkey == null || subkey.getKeyID() == this.keyId()) {
            throw new IllegalStateException("Only a key that signs with a subkey is extended");
        }
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA);
            hashed.setKeyExpirationTime(false, valid.getSeconds());
            final PGPSignatureSubpacketGenerator unhashed = new PGPSignatureSubpacketGenerator();
            unhashed.addEmbeddedSignature(
                false,
                TestPgpKeys.certify(
                    PGPSignature.PRIMARYKEY_BINDING, this.signer,
                    this.published.getPublicKey(), subkey, null, null
                )
            );
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        subkey,
                        TestPgpKeys.certify(
                            PGPSignature.SUBKEY_BINDING, this.master.getPrivateKey(),
                            this.published.getPublicKey(), subkey, hashed.generate(),
                            unhashed.generate()
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }

    /**
     * This key as published again with a new certification of its user id
     * by its primary key, valid for a span after the key's creation: how a
     * publisher extends the expiry of a primary key.
     *
     * @param valid How long the key is valid after its creation
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys renewed(final Duration valid) {
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
            hashed.setKeyExpirationTime(false, valid.getSeconds());
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
                )
            );
            gen.init(PGPSignature.POSITIVE_CERTIFICATION, this.master.getPrivateKey());
            gen.setHashedSubpackets(hashed.generate());
            final PGPPublicKey primary = this.published.getPublicKey();
            final String user = primary.getUserIDs().next();
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        primary, user, gen.generateCertification(user, primary)
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with a new signing subkey bound by its
     * primary key.
     *
     * @return The key as published again; it signs with the new subkey
     */
    public TestPgpKeys withNewSubkey() {
        return this.added(this.master);
    }

    /**
     * This key as published again with a new signing subkey whose binding
     * was made by another primary key, not by this key's.
     *
     * @return The key as published again; it signs with the new subkey
     */
    public TestPgpKeys withForeignSubkey() {
        try {
            return this.added(TestPgpKeys.pair(new Date()));
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with another key's signing subkey, its
     * public part only, bound for signing by this key's primary key, without
     * the subkey's back-signature: the crafted key of the negative tests.
     * Anyone can publish such a key without the other key's private keys.
     * The other key's subkey id is then also an id of this key.
     *
     * @param other Key that signs with a subkey
     * @return The key as published again; it still signs with its own key
     */
    public TestPgpKeys withSubkeyOf(final TestPgpKeys other) {
        return this.withSubkeyOf(other, false);
    }

    /**
     * This key as published again with another key's signing subkey, its
     * public part only, bound for signing by this key's primary key. Without
     * the other key's private subkey no back-signature over this primary key
     * can be made: the binding carries none, or the back-signature the
     * subkey made for the other key's primary key, copied into the unhashed
     * area, where nothing the primary key signs covers it.
     *
     * @param other Key that signs with a subkey
     * @param copied Whether the binding carries the back-signature copied from
     *  the other key's binding
     * @return The key as published again; it still signs with its own key
     */
    public TestPgpKeys withSubkeyOf(final TestPgpKeys other, final boolean copied) {
        try {
            PGPPublicKey bare = other.published.getPublicKey(other.signer.getKeyID());
            final PGPSignatureSubpacketGenerator unhashed = new PGPSignatureSubpacketGenerator();
            final Iterator<PGPSignature> bindings =
                bare.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
            while (bindings.hasNext()) {
                final PGPSignature binding = bindings.next();
                if (copied) {
                    for (final PGPSignatureSubpacketVector area : Arrays.asList(
                        binding.getHashedSubPackets(), binding.getUnhashedSubPackets()
                    )) {
                        if (area != null) {
                            for (final PGPSignature back : area.getEmbeddedSignatures()) {
                                unhashed.addEmbeddedSignature(false, back);
                            }
                        }
                    }
                }
                bare = PGPPublicKey.removeCertification(bare, binding);
            }
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA);
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        bare,
                        TestPgpKeys.certify(
                            PGPSignature.SUBKEY_BINDING, this.master.getPrivateKey(),
                            this.published.getPublicKey(), bare, hashed.generate(),
                            unhashed.generate()
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
    }

    /**
     * Whether the newest binding of the subkey that signs carries an
     * embedded primary key binding signature (type {@code 0x19}), in either
     * area, whether it verifies or not.
     *
     * @return False for a key that signs with its primary key
     */
    public boolean backSigned() {
        return this.backSigned(this.signer.getKeyID());
    }

    /**
     * Whether the newest binding of a subkey of this key carries an embedded
     * primary key binding signature (type {@code 0x19}), in either area,
     * whether it verifies or not.
     *
     * @param id Id of the subkey
     * @return False for the primary key or an id this key does not hold
     */
    public boolean backSigned(final long id) {
        final PGPPublicKey subkey = this.published.getPublicKey(id);
        boolean res = false;
        if (subkey != null && subkey.getKeyID() != this.keyId()) {
            PGPSignature newest = null;
            final Iterator<PGPSignature> bindings =
                subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
            while (bindings.hasNext()) {
                final PGPSignature binding = bindings.next();
                if (newest == null || binding.getCreationTime().after(newest.getCreationTime())) {
                    newest = binding;
                }
            }
            res = newest != null && (TestPgpKeys.embedsBackSignature(newest.getHashedSubPackets())
                || TestPgpKeys.embedsBackSignature(newest.getUnhashedSubPackets()));
        }
        return res;
    }

    /**
     * This key as published again with a revocation of its primary key.
     *
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys revoked() {
        try {
            final PGPPublicKey primary = this.published.getPublicKey();
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        primary,
                        TestPgpKeys.certify(
                            PGPSignature.KEY_REVOCATION, this.master.getPrivateKey(),
                            primary, null, null
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with a revocation of the subkey that
     * signs, made by its primary key; the primary key stays valid.
     *
     * @return The key as published again; it signs with the same subkey
     */
    public TestPgpKeys withSubkeyRevoked() {
        if (this.signer.getKeyID() == this.published.getPublicKey().getKeyID()) {
            throw new IllegalStateException("The key signs with its primary key");
        }
        return this.withSubkeyRevoked(this.signer.getKeyID());
    }

    /**
     * This key as published again with a revocation of one of its subkeys,
     * made by its primary key: a subkey it bound, its own or another key's
     * ({@link #withSubkeyOf}).
     *
     * @param keyId Id of the subkey
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys withSubkeyRevoked(final long keyId) {
        final PGPPublicKey primary = this.published.getPublicKey();
        final PGPPublicKey subkey = this.published.getPublicKey(keyId);
        if (subkey == null || keyId == primary.getKeyID()) {
            throw new IllegalStateException("The key has no such subkey");
        }
        try {
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        subkey,
                        TestPgpKeys.certify(
                            PGPSignature.SUBKEY_REVOCATION, this.master.getPrivateKey(),
                            primary, subkey, null
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key with a binding of its signing subkey made by another key,
     * stating a later expiry: what someone without the primary key's
     * private key can add to a published copy.
     *
     * @param valid Expiry the binding states, after the subkey's creation
     * @return The tampered key; it signs with the same subkey
     */
    public TestPgpKeys withStrangerBinding(final Duration valid) {
        final PGPPublicKey subkey = this.published.getPublicKey(this.signer.getKeyID());
        if (subkey == null || subkey.getKeyID() == this.keyId()) {
            throw new IllegalStateException("Only a key that signs with a subkey is bound");
        }
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA);
            hashed.setKeyExpirationTime(false, valid.getSeconds());
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        subkey,
                        TestPgpKeys.certify(
                            PGPSignature.SUBKEY_BINDING,
                            TestPgpKeys.pair(new Date()).getPrivateKey(),
                            this.published.getPublicKey(), subkey, hashed.generate()
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key with a certification of its user id that names the primary
     * key as its issuer but was made by another key, stating a later expiry
     * and that the key signs.
     *
     * @param valid Expiry the certification states, after the key's creation
     * @return The tampered key; it signs with the same key
     */
    public TestPgpKeys withForgedSelfCertification(final Duration valid) {
        try {
            final PGPPrivateKey stranger = TestPgpKeys.pair(new Date()).getPrivateKey();
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
            hashed.setKeyExpirationTime(false, valid.getSeconds());
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
                )
            );
            gen.init(
                PGPSignature.POSITIVE_CERTIFICATION,
                new PGPPrivateKey(
                    this.keyId(), stranger.getPublicKeyPacket(), stranger.getPrivateKeyDataPacket()
                )
            );
            gen.setHashedSubpackets(hashed.generate());
            final PGPPublicKey primary = this.published.getPublicKey();
            final String user = primary.getUserIDs().next();
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        primary, user, gen.generateCertification(user, primary)
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key with certifications nobody can check it against: half are
     * certifications of its user id by another key, half are revocations
     * that name the primary key as issuer but were made by another key.
     *
     * @param count Number of junk certifications
     * @return The tampered key; it signs with the same key
     */
    public TestPgpKeys withJunk(final int count) {
        try {
            final PGPPrivateKey stranger = TestPgpKeys.pair(new Date()).getPrivateKey();
            final PGPPrivateKey impostor = new PGPPrivateKey(
                this.keyId(), stranger.getPublicKeyPacket(), stranger.getPrivateKeyDataPacket()
            );
            PGPPublicKey primary = this.published.getPublicKey();
            final String user = primary.getUserIDs().next();
            for (int idx = 0; idx < count; idx += 1) {
                final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                    new BcPGPContentSignerBuilder(
                        PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
                    )
                );
                if (idx % 2 == 0) {
                    gen.init(PGPSignature.CASUAL_CERTIFICATION, stranger);
                    primary = PGPPublicKey.addCertification(
                        primary, user, gen.generateCertification(user, primary)
                    );
                } else {
                    gen.init(PGPSignature.KEY_REVOCATION, impostor);
                    primary = PGPPublicKey.addCertification(
                        primary, gen.generateCertification(primary)
                    );
                }
            }
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(this.published, primary), this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key with more user ids, each certified by its primary key.
     *
     * @param prefix Prefix of the new user ids
     * @param count Number of new user ids
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys withUserIds(final String prefix, final int count) {
        try {
            PGPPublicKey primary = this.published.getPublicKey();
            for (int idx = 0; idx < count; idx += 1) {
                final String user = prefix + idx + "@example.com";
                final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                    new BcPGPContentSignerBuilder(
                        PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
                    )
                );
                gen.init(PGPSignature.POSITIVE_CERTIFICATION, this.master.getPrivateKey());
                primary = PGPPublicKey.addCertification(
                    primary, user, gen.generateCertification(user, primary)
                );
            }
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(this.published, primary), this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A key whose primary key signs and names another key's primary key its
     * designated revoker: a revocation-key subpacket (class {@code 0x80}) in
     * the hashed area of a direct-key self-signature, as
     * {@code gpg --edit-key <key> addrevoker} writes it.
     *
     * @param user User id
     * @param revoker Key whose primary key may revoke the new key
     * @return New key
     */
    public static TestPgpKeys withRevoker(final String user, final TestPgpKeys revoker) {
        final TestPgpKeys key = TestPgpKeys.generate(user);
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.addRevocationKey(
                false, PublicKeyAlgorithmTags.RSA_GENERAL,
                revoker.published.getPublicKey().getFingerprint()
            );
            final PGPPublicKey primary = key.published.getPublicKey();
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    key.published,
                    PGPPublicKey.addCertification(
                        primary,
                        TestPgpKeys.certify(
                            PGPSignature.DIRECT_KEY, key.master.getPrivateKey(), primary, null,
                            hashed.generate()
                        )
                    )
                ),
                key.master, key.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with a revocation of its primary key made
     * by another key's primary key, now.
     *
     * @param revoker Key whose primary key revokes this one
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys revokedBy(final TestPgpKeys revoker) {
        return this.revokedBy(revoker, Instant.now());
    }

    /**
     * This key as published again with a revocation of its primary key made
     * by another key's primary key at a given time.
     *
     * @param revoker Key whose primary key revokes this one
     * @param when Creation time of the revocation
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys revokedBy(final TestPgpKeys revoker, final Instant when) {
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setSignatureCreationTime(false, Date.from(when));
            final PGPPublicKey primary = this.published.getPublicKey();
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published,
                    PGPPublicKey.addCertification(
                        primary,
                        TestPgpKeys.certify(
                            PGPSignature.KEY_REVOCATION, revoker.master.getPrivateKey(),
                            primary, null, hashed.generate()
                        )
                    )
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with the revocations another key's primary
     * key carries, made by any key: each names its issuer, but none verifies
     * over this key.
     *
     * @param other Key whose revocations are copied
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys withRevocationsOf(final TestPgpKeys other) {
        PGPPublicKey primary = this.published.getPublicKey();
        final Iterator<PGPSignature> sigs =
            other.published.getPublicKey().getSignaturesOfType(PGPSignature.KEY_REVOCATION);
        while (sigs.hasNext()) {
            primary = PGPPublicKey.addCertification(primary, sigs.next());
        }
        return new TestPgpKeys(
            PGPPublicKeyRing.insertPublicKey(this.published, primary), this.master, this.signer
        );
    }

    /**
     * A key whose primary key signs and has no user id: its only
     * self-signature is a direct-key signature.
     *
     * @return New key
     */
    public static TestPgpKeys withoutUserId() {
        try {
            final PGPKeyPair primary = TestPgpKeys.pair(new Date());
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
            return new TestPgpKeys(
                new PGPPublicKeyRing(
                    List.of(
                        PGPPublicKey.addCertification(
                            primary.getPublicKey(),
                            TestPgpKeys.certify(
                                PGPSignature.DIRECT_KEY, primary.getPrivateKey(),
                                primary.getPublicKey(), null, hashed.generate()
                            )
                        )
                    )
                ),
                primary, primary.getPrivateKey()
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with its first user id revoked by its
     * primary key (a certification revocation, type {@code 0x30}), made
     * after every certification of it.
     *
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys withUserIdRevoked() {
        final String user = this.published.getPublicKey().getUserIDs().next();
        return new TestPgpKeys(
            PGPPublicKeyRing.insertPublicKey(
                this.published,
                this.userIdSignature(
                    this.published.getPublicKey(), user,
                    PGPSignature.CERTIFICATION_REVOCATION, 0, Instant.now().plusSeconds(1)
                )
            ),
            this.master, this.signer
        );
    }

    /**
     * This key as published again with one more user id, certified by its
     * primary key with key flags a second after now, and, when asked,
     * revoked by it a second after that.
     *
     * @param user User id
     * @param flags Key flags the certification states
     * @param revoked Whether the user id is revoked
     * @return The key as published again; it signs with the same key
     */
    public TestPgpKeys withUserId(final String user, final int flags, final boolean revoked) {
        final Instant when = Instant.now().plusSeconds(1);
        PGPPublicKey primary = this.userIdSignature(
            this.published.getPublicKey(), user, PGPSignature.POSITIVE_CERTIFICATION, flags, when
        );
        if (revoked) {
            primary = this.userIdSignature(
                primary, user, PGPSignature.CERTIFICATION_REVOCATION, 0, when.plusSeconds(1)
            );
        }
        return new TestPgpKeys(
            PGPPublicKeyRing.insertPublicKey(this.published, primary), this.master, this.signer
        );
    }

    /**
     * Sign data with the primary key, whatever its key flags say.
     *
     * @param data Data
     * @return ASCII-armored detached signature
     */
    public byte[] signWithPrimary(final byte[] data) {
        return TestPgpKeys.signed(this.master.getPrivateKey(), data, Instant.now());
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
     * Several public keys in one ASCII-armored block, the way
     * {@code gpg --export --armor} writes more than one key.
     *
     * @param keys Keys
     * @return Armored block holding every key
     */
    public static byte[] block(final TestPgpKeys... keys) {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = new ArmoredOutputStream(bytes)) {
            for (final TestPgpKeys key : keys) {
                key.published.encode(armor);
            }
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        }
        return bytes.toByteArray();
    }

    /**
     * Id of a key or subkey as 16 upper-case hex digits.
     *
     * @param keyId Key id
     * @return Hex key id
     */
    public static String hex(final long keyId) {
        return String.format(Locale.ROOT, "%016X", keyId);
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
     * Fingerprint of the primary key, 40 upper-case hex digits.
     *
     * @return Fingerprint
     */
    public String fingerprint() {
        final StringBuilder hex = new StringBuilder(40);
        for (final byte part : this.published.getPublicKey().getFingerprint()) {
            hex.append(String.format(Locale.ROOT, "%02X", part));
        }
        return hex.toString();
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
        return TestPgpKeys.signed(this.signer, data, when);
    }

    /**
     * A detached signature made with a private key.
     *
     * @param key Private key
     * @param data Data
     * @param when Creation time of the signature
     * @return ASCII-armored detached signature
     */
    private static byte[] signed(final PGPPrivateKey key, final byte[] data, final Instant when) {
        try {
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    key.getPublicKeyPacket().getAlgorithm(), HashAlgorithmTags.SHA256
                )
            );
            gen.init(PGPSignature.BINARY_DOCUMENT, key);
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
     * Generate a key; the primary key of a key with an unfit subkey signs.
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
        return TestPgpKeys.create(user, kind, kind != Subkey.SIGNING, revoked, created, valid);
    }

    /**
     * Generate a key.
     *
     * @param user User id
     * @param kind Kind of subkey
     * @param signs Whether the primary key may sign data
     * @param revoked Whether the primary key is revoked
     * @param created When the keys were created
     * @param valid How long the key that signs is valid (the primary key
     *  without a subkey), zero for ever
     * @return New key
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static TestPgpKeys create(
        final String user, final Subkey kind, final boolean signs, final boolean revoked,
        final Instant created, final Duration valid
    ) {
        final Duration primary;
        final Duration subkey;
        if (kind == Subkey.NONE) {
            primary = valid;
            subkey = Duration.ZERO;
        } else {
            primary = Duration.ZERO;
            subkey = valid;
        }
        return TestPgpKeys.create(user, kind, signs, revoked, created, primary, subkey);
    }

    /**
     * Generate a key.
     *
     * @param user User id
     * @param kind Kind of subkey
     * @param signs Whether the primary key may sign data
     * @param revoked Whether the primary key is revoked
     * @param created When the keys were created
     * @param valid How long the primary key is valid, zero for ever
     * @param subvalid How long the subkey is valid, zero for ever
     * @return New key
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static TestPgpKeys create(
        final String user, final Subkey kind, final boolean signs, final boolean revoked,
        final Instant created, final Duration valid, final Duration subvalid
    ) {
        try {
            final Date date = Date.from(created);
            final PGPKeyPair primary = TestPgpKeys.pair(date);
            final PGPSignatureSubpacketGenerator flags = new PGPSignatureSubpacketGenerator();
            flags.setSignatureCreationTime(false, date);
            if (signs) {
                flags.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
            } else {
                flags.setKeyFlags(false, KeyFlags.CERTIFY_OTHER);
            }
            if (!valid.isZero()) {
                flags.setKeyExpirationTime(false, valid.getSeconds());
            }
            final PGPKeyRingGenerator gen = TestPgpKeys.generator(primary, user, flags.generate());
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
                if (!subvalid.isZero()) {
                    subflags.setKeyExpirationTime(false, subvalid.getSeconds());
                }
                if (kind == Subkey.ENCRYPTION) {
                    gen.addSubKey(sub, subflags.generate(), null);
                } else {
                    // A subkey that may sign signs its own binding back, as
                    // GnuPG makes it.
                    gen.addSubKey(sub, subflags.generate(), null, TestPgpKeys.signer(sub));
                }
            }
            PGPPublicKeyRing published = gen.generatePublicKeyRing();
            final PGPPublicKey master = published.getPublicKey();
            final PGPPrivateKey owner = primary.getPrivateKey();
            PGPPrivateKey signer = owner;
            if (sub != null) {
                signer = sub.getPrivateKey();
                final PGPPublicKey subkey = published.getPublicKey(sub.getKeyID());
                if (kind == Subkey.REVOKED) {
                    published = PGPPublicKeyRing.insertPublicKey(
                        published,
                        PGPPublicKey.addCertification(
                            subkey,
                            TestPgpKeys.certify(
                                PGPSignature.SUBKEY_REVOCATION, owner, master, subkey, null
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
                    final PGPSignatureSubpacketGenerator hashed =
                        new PGPSignatureSubpacketGenerator();
                    hashed.setKeyFlags(false, KeyFlags.SIGN_DATA);
                    published = PGPPublicKeyRing.insertPublicKey(
                        published,
                        PGPPublicKey.addCertification(
                            bare,
                            TestPgpKeys.certify(
                                PGPSignature.SUBKEY_BINDING, stranger.getPrivateKey(),
                                master, bare, hashed.generate()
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
                        TestPgpKeys.certify(PGPSignature.KEY_REVOCATION, owner, master, null, null)
                    )
                );
            }
            return new TestPgpKeys(published, primary, signer);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key as published again with a new subkey bound with no key flags
     * and no back-signature, as keys from before key flags were bound: an
     * X25519 (ECDH) subkey, which cannot sign, or an RSA one, which can.
     *
     * @param encryptionOnly Whether the subkey's algorithm cannot sign
     * @return The key as published again; it still signs with its own key
     */
    public TestPgpKeys withFlaglessSubkey(final boolean encryptionOnly) {
        try {
            final PGPKeyPair sub;
            if (encryptionOnly) {
                final X25519KeyPairGenerator x25519 = new X25519KeyPairGenerator();
                x25519.init(new X25519KeyGenerationParameters(new SecureRandom()));
                sub = new BcPGPKeyPair(
                    PublicKeyAlgorithmTags.ECDH, x25519.generateKeyPair(), new Date()
                );
            } else {
                sub = TestPgpKeys.pair(new Date());
            }
            final PGPKeyRingGenerator gen = TestPgpKeys.generator(this.master, "binder", null);
            gen.addSubKey(sub, null, null);
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published, gen.generatePublicKeyRing().getPublicKey(sub.getKeyID())
                ),
                this.master, this.signer
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * This key with a new signing subkey, bound by a primary key: this key's
     * own, or another one.
     *
     * @param binder Primary key that binds the subkey
     * @return The key as published again; it signs with the new subkey
     */
    private TestPgpKeys added(final PGPKeyPair binder) {
        try {
            final PGPKeyPair sub = TestPgpKeys.pair(new Date());
            final PGPSignatureSubpacketGenerator subflags = new PGPSignatureSubpacketGenerator();
            subflags.setKeyFlags(false, KeyFlags.SIGN_DATA);
            final PGPKeyRingGenerator gen = TestPgpKeys.generator(binder, "binder", null);
            gen.addSubKey(sub, subflags.generate(), null, TestPgpKeys.signer(sub));
            return new TestPgpKeys(
                PGPPublicKeyRing.insertPublicKey(
                    this.published, gen.generatePublicKeyRing().getPublicKey(sub.getKeyID())
                ),
                this.master, sub.getPrivateKey()
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A primary key with one more signature of its primary key over a user
     * id: a certification or a certification revocation.
     *
     * @param primary Primary key
     * @param user User id
     * @param type Signature type
     * @param flags Key flags to state, zero for none
     * @param when Creation time of the signature
     * @return The primary key with the signature
     */
    private PGPPublicKey userIdSignature(
        final PGPPublicKey primary, final String user, final int type, final int flags,
        final Instant when
    ) {
        try {
            final PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
            hashed.setSignatureCreationTime(false, Date.from(when));
            if (flags != 0) {
                hashed.setKeyFlags(false, flags);
            }
            final PGPSignatureGenerator gen = new PGPSignatureGenerator(
                new BcPGPContentSignerBuilder(
                    PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
                )
            );
            gen.init(type, this.master.getPrivateKey());
            gen.setHashedSubpackets(hashed.generate());
            return PGPPublicKey.addCertification(
                primary, user, gen.generateCertification(user, primary)
            );
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A key ring generator for a primary key.
     *
     * @param primary Primary key
     * @param user User id
     * @param hashed Hashed subpackets of the user id certification, or null
     * @return Generator
     * @throws PGPException On a PGP failure
     */
    private static PGPKeyRingGenerator generator(
        final PGPKeyPair primary, final String user, final PGPSignatureSubpacketVector hashed
    ) throws PGPException {
        return new PGPKeyRingGenerator(
            PGPSignature.POSITIVE_CERTIFICATION, primary, user,
            new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1),
            hashed, null,
            new BcPGPContentSignerBuilder(
                primary.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256
            ),
            new BcPBESecretKeyEncryptorBuilder(
                PGPEncryptedData.AES_256,
                new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA256)
            ).build(new char[0])
        );
    }

    /**
     * A certification by a key: a binding or revocation of a subkey, or a
     * revocation of a primary key.
     *
     * @param type Signature type
     * @param key Private key that certifies
     * @param master Primary key
     * @param subkey Subkey, or null to certify the primary key
     * @param hashed Hashed subpackets to state, or null for none
     * @return The certification
     * @throws PGPException On a PGP failure
     */
    private static PGPSignature certify(
        final int type, final PGPPrivateKey key, final PGPPublicKey master,
        final PGPPublicKey subkey, final PGPSignatureSubpacketVector hashed
    ) throws PGPException {
        return TestPgpKeys.certify(type, key, master, subkey, hashed, null);
    }

    /**
     * A certification by a key, with subpackets in both areas: a binding or
     * revocation of a subkey, a subkey's back-signature (type {@code 0x19},
     * made by the subkey), or a revocation of a primary key.
     *
     * @param type Signature type
     * @param key Private key that certifies
     * @param master Primary key
     * @param subkey Subkey, or null to certify the primary key
     * @param hashed Hashed subpackets to state, or null for none
     * @param unhashed Unhashed subpackets, or null for none
     * @return The certification
     * @throws PGPException On a PGP failure
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static PGPSignature certify(
        final int type, final PGPPrivateKey key, final PGPPublicKey master,
        final PGPPublicKey subkey, final PGPSignatureSubpacketVector hashed,
        final PGPSignatureSubpacketVector unhashed
    ) throws PGPException {
        final PGPSignatureGenerator gen = new PGPSignatureGenerator(
            new BcPGPContentSignerBuilder(
                PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256
            )
        );
        gen.init(type, key);
        if (hashed != null) {
            gen.setHashedSubpackets(hashed);
        }
        if (unhashed != null) {
            gen.setUnhashedSubpackets(unhashed);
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
     * What makes the back-signature of a subkey that may sign: the subkey.
     *
     * @param sub Subkey
     * @return Signer of its back-signature
     */
    private static BcPGPContentSignerBuilder signer(final PGPKeyPair sub) {
        return new BcPGPContentSignerBuilder(
            sub.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256
        );
    }

    /**
     * Whether subpackets embed a primary key binding signature.
     *
     * @param area Hashed or unhashed subpackets, or null
     * @return Whether one is embedded
     */
    private static boolean embedsBackSignature(final PGPSignatureSubpacketVector area) {
        boolean res = false;
        if (area != null) {
            try {
                for (final PGPSignature sig : area.getEmbeddedSignatures()) {
                    res = res || sig.getSignatureType() == PGPSignature.PRIMARYKEY_BINDING;
                }
            } catch (final PGPException err) {
                throw new IllegalStateException(err);
            }
        }
        return res;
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
