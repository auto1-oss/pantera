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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;

/**
 * The keys that may have revoked a key as its designated revoker: those of
 * the same armored block and those of the same scope.
 *
 * <p>A primary key may name other keys its designated revokers
 * ({@link SelfSignatures#revokers}). A key revocation one of them made
 * revokes the key when it verifies with the revoker's key, found here by its
 * full fingerprint, as GnuPG applies it ({@code check_revocation_keys} in
 * {@code g10/sig-check.c}): the revoker's key must be valid
 * ({@link SelfSignatures#valid}) and not newer than the revocation, and may
 * itself be revoked or expired. A revocation whose revoker's key is not here
 * is ignored, as GnuPG ignores it until the revoker's key is in the keyring:
 * the key may be revoked, and nobody here can tell.</p>
 *
 * <p>The keys are read when a key first carries a revocation by a
 * designated revoker, never before, and once. An instance is used by one
 * thread, while one key or one scope is read: verifying changes the state of
 * the signature objects it reads.</p>
 *
 * @since 2.2.21
 */
final class Revokers {

    /**
     * No keys beside those of the block.
     */
    static final Revokers NONE = new Revokers(List.of());

    /**
     * Where the keys come from.
     */
    private final List<Supplier<List<PGPPublicKeyRing>>> sources;

    /**
     * The keys, read on first use.
     */
    private List<PGPPublicKeyRing> cache;

    /**
     * Ctor.
     *
     * @param sources Where the keys come from
     */
    private Revokers(final List<Supplier<List<PGPPublicKeyRing>>> sources) {
        this.sources = sources;
    }

    /**
     * The keys of a block.
     *
     * @param rings Keys
     * @return Revokers
     */
    static Revokers of(final List<PGPPublicKeyRing> rings) {
        return new Revokers(List.of(() -> rings));
    }

    /**
     * The keys stored in a scope, read from the rows on first use, once for
     * this instance and every one made {@link #with} it. A row that cannot
     * be read gives none.
     *
     * @param rows Every stored key of the scope
     * @return Revokers
     */
    static Revokers rows(final List<ScopedKeyring.ScopedKey> rows) {
        final List<List<PGPPublicKeyRing>> read = new ArrayList<>(1);
        return new Revokers(
            List.of(
                () -> {
                    if (read.isEmpty()) {
                        final List<PGPPublicKeyRing> res = new ArrayList<>(rows.size());
                        for (final ScopedKeyring.ScopedKey row : rows) {
                            res.addAll(Revokers.read(row));
                        }
                        read.add(res);
                    }
                    return read.get(0);
                }
            )
        );
    }

    /**
     * These keys and those of a block, the block's first.
     *
     * @param block Keys of the block
     * @return Revokers
     */
    Revokers with(final List<PGPPublicKeyRing> block) {
        final List<Supplier<List<PGPPublicKeyRing>>> all = new ArrayList<>(this.sources.size() + 1);
        all.add(() -> block);
        all.addAll(this.sources);
        return new Revokers(all);
    }

    /**
     * Whether a designated revoker of a primary key revoked it: a key
     * revocation made by one of them that verifies with the revoker's key.
     *
     * @param primary Primary key
     * @return Whether it is revoked
     */
    boolean revoked(final PGPPublicKey primary) {
        final List<PGPSignature> sigs = Revokers.revocations(primary);
        boolean res = false;
        if (!sigs.isEmpty()) {
            final List<byte[]> named = SelfSignatures.revokers(primary);
            for (final PGPSignature sig : sigs) {
                for (final byte[] fpr : named) {
                    if (!res && SelfSignatures.keyId(fpr) == sig.getKeyID()) {
                        res = this.verifies(sig, primary, fpr);
                    }
                }
            }
        }
        return res;
    }

    /**
     * The designated revokers that made a key revocation of a primary key
     * and whose keys are not here, so the revocation cannot be verified.
     *
     * @param primary Primary key
     * @return Their fingerprints, 40 or 64 upper-case hex digits
     */
    List<String> missing(final PGPPublicKey primary) {
        final Set<String> res = new LinkedHashSet<>();
        final List<PGPSignature> sigs = Revokers.revocations(primary);
        if (!sigs.isEmpty()) {
            final List<byte[]> named = SelfSignatures.revokers(primary);
            for (final PGPSignature sig : sigs) {
                for (final byte[] fpr : named) {
                    if (SelfSignatures.keyId(fpr) == sig.getKeyID()
                        && this.find(fpr).isEmpty()) {
                        res.add(Revokers.hex(fpr));
                    }
                }
            }
        }
        return List.copyOf(res);
    }

    /**
     * The key revocations of a primary key made by another key.
     *
     * @param primary Primary key
     * @return Revocations
     */
    static List<PGPSignature> revocations(final PGPPublicKey primary) {
        final List<PGPSignature> res = new ArrayList<>(1);
        final Iterator<PGPSignature> sigs =
            primary.getSignaturesOfType(PGPSignature.KEY_REVOCATION);
        while (sigs.hasNext()) {
            final PGPSignature sig = sigs.next();
            if (sig.getKeyID() != primary.getKeyID()) {
                res.add(sig);
            }
        }
        return res;
    }

    /**
     * Whether a key revocation verifies with a designated revoker's key.
     *
     * @param sig Key revocation
     * @param primary Primary key it revokes
     * @param fpr Fingerprint of the designated revoker
     * @return Whether it verifies with a valid key of that fingerprint not
     *  newer than the revocation
     */
    private boolean verifies(final PGPSignature sig, final PGPPublicKey primary, final byte[] fpr) {
        boolean res = false;
        for (final Candidate cand : this.find(fpr)) {
            if (!res && !cand.key().getCreationTime().after(sig.getCreationTime())
                && SelfSignatures.valid(cand.primary(), cand.key())) {
                try {
                    sig.init(new BcPGPContentVerifierBuilderProvider(), cand.key());
                    res = sig.verifyCertification(primary);
                } catch (final PGPException | RuntimeException err) {
                    res = false;
                }
            }
        }
        return res;
    }

    /**
     * The keys here with a fingerprint.
     *
     * @param fpr Fingerprint
     * @return Keys, with their primary keys
     */
    private List<Candidate> find(final byte[] fpr) {
        final List<Candidate> res = new ArrayList<>(1);
        for (final PGPPublicKeyRing ring : this.keys()) {
            final Iterator<PGPPublicKey> keys = ring.getPublicKeys();
            while (keys.hasNext()) {
                final PGPPublicKey key = keys.next();
                if (Arrays.equals(key.getFingerprint(), fpr)) {
                    res.add(new Candidate(ring.getPublicKey(), key));
                }
            }
        }
        return res;
    }

    /**
     * The keys, read once.
     *
     * @return Keys
     */
    private List<PGPPublicKeyRing> keys() {
        if (this.cache == null) {
            final List<PGPPublicKeyRing> all = new ArrayList<>();
            for (final Supplier<List<PGPPublicKeyRing>> source : this.sources) {
                all.addAll(source.get());
            }
            this.cache = all;
        }
        return this.cache;
    }

    /**
     * The keys of a stored row.
     *
     * @param row Stored key
     * @return Its keys; none when it cannot be read, which is logged when
     *  the scope is read ({@code pgp_key_read})
     */
    private static List<PGPPublicKeyRing> read(final ScopedKeyring.ScopedKey row) {
        List<PGPPublicKeyRing> res;
        try {
            res = ArmoredKey.rings(row.armored().getBytes(StandardCharsets.UTF_8));
        } catch (final IOException | PGPException | RuntimeException err) {
            res = List.of();
        }
        return res;
    }

    /**
     * A fingerprint as upper-case hex digits.
     *
     * @param fpr Fingerprint
     * @return Hex
     */
    private static String hex(final byte[] fpr) {
        final StringBuilder res = new StringBuilder(fpr.length * 2);
        for (final byte part : fpr) {
            res.append(String.format(Locale.ROOT, "%02X", part));
        }
        return res.toString();
    }

    /**
     * A key that may be a designated revoker.
     *
     * @param primary Its primary key
     * @param key The key: the primary key or one of its subkeys
     */
    private record Candidate(PGPPublicKey primary, PGPPublicKey key) {
    }
}
