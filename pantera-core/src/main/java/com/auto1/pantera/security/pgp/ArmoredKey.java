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
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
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
 * direct-key signatures and its user ids with their certifications and
 * revocations by the primary key itself; on each subkey, its bindings and
 * revocations by the primary key. User ids without such a certification,
 * certifications by other keys, user attributes, and subkeys the primary key
 * neither bound nor revoked are dropped, as is every signature that does not
 * verify. The one exception: key revocations made by a key the primary key
 * named its designated revoker are kept as they are, at most
 * {@value #MAX_DESIGNATED}, as GnuPG keeps them: only the revoker's key,
 * from the same block or the same scope, tells whether one verifies
 * ({@link Revokers}). So a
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
     * The most key revocations by designated revokers a key keeps
     * ({@link #kept}). Nobody here can tell one that verifies from one that
     * does not before the revoker's key is at hand, so a copy of the key
     * cannot grow the stored one with more.
     */
    static final int MAX_DESIGNATED = 8;

    /**
     * Length of a v4 fingerprint in bytes; the table keeps 40 hex digits.
     */
    private static final int FINGERPRINT = 20;

    /**
     * A key id as a stored row is keyed by: 16 upper-case hex digits.
     */
    private static final Pattern KEY_ID = Pattern.compile("[0-9A-F]{16}");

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
     * A key that may verify a data signature, with how long it is valid, as
     * decided once when the key was indexed ({@link #keys(String)}). Checking
     * a data signature reads these values only: it never verifies a
     * self-signature of a shared key again ({@link SelfSignatures}).
     *
     * @param key The key or subkey
     * @param validSeconds How long it is valid after its creation, as its
     *  primary key's newest verified self-signature or binding says, for a
     *  subkey no longer than its primary key; zero for ever
     */
    public record Signer(PGPPublicKey key, long validSeconds) {
    }

    /**
     * What a stored row stands for.
     *
     * @param keys Keys and subkeys fit to verify, by their 64-bit id
     * @param unbacked Ids, 16 upper-case hex digits, of the subkeys bound to
     *  sign that are left out because their binding carries no
     *  back-signature of the subkey that verifies
     */
    public record Read(Map<Long, Signer> keys, List<String> unbacked) {

        /**
         * Ctor.
         *
         * @param keys Keys and subkeys fit to verify
         * @param unbacked Subkeys left out for want of a back-signature
         */
        public Read {
            keys = Map.copyOf(keys);
            unbacked = List.copyOf(unbacked);
        }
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
        final ArmoredKey key = ArmoredKey.read(data);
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
     * signature that verifies), that a designated revoker revoked with a
     * revocation that verifies with the revoker's key from the same block
     * ({@link Revokers}), or that has no valid user id (one it certified and
     * did not revoke, {@link SelfSignatures#self}), gives none, not even its
     * subkeys. Otherwise: the primary key, unless its
     * newest verified self-signature states key flags without
     * {@code SIGN_DATA}; and each subkey whose newest binding by the primary
     * key verifies and, when it states key flags, includes {@code SIGN_DATA},
     * carries the subkey's back-signature that verifies
     * ({@link SelfSignatures#crossCertified}), and that the primary key did
     * not revoke. A subkey for encryption only needs no back-signature: it
     * gives no key either way. Only signatures that verify
     * count ({@link SelfSignatures}). Each key carries the expiry that same
     * self-signature or binding states; a subkey is valid only while its
     * primary key is, so its expiry is cut at the primary key's
     * ({@link SelfSignatures#within}), and a subkey made after its primary
     * key expired gives no key. Whether a key had expired is a question of
     * the data signature's time, which {@link PgpVerifier} answers.</p>
     *
     * @param armored ASCII-armored public keys as stored
     * @return Keys and subkeys fit to verify, by their 64-bit id
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static Map<Long, Signer> keys(final String armored) {
        return ArmoredKey.keys(armored, Revokers.NONE);
    }

    /**
     * The keys of stored armored keys that may verify a data signature, as
     * {@link #keys(String)} gives them, with the keys of their scope as
     * designated revokers beside those of the block.
     *
     * @param armored ASCII-armored public keys as stored
     * @param scope Keys of the scope
     * @return Keys and subkeys fit to verify, by their 64-bit id
     * @throws IllegalArgumentException When armored cannot be read
     */
    static Map<Long, Signer> keys(final String armored, final Revokers scope) {
        final Map<Long, Signer> keys = new HashMap<>();
        try {
            final List<PGPPublicKeyRing> rings =
                ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8));
            final Revokers revokers = scope.with(rings);
            for (final PGPPublicKeyRing ring : rings) {
                keys.putAll(ArmoredKey.index(ring, new HashSet<>(), revokers));
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Stored OpenPGP key cannot be read", err);
        }
        return keys;
    }

    /**
     * The keys a stored row stands for that may verify a data signature,
     * by key id: those of the key whose primary key has the row's id, with
     * its subkeys, as {@link #keys(String)} gives them.
     *
     * <p>Rows added by hand on 2.2.20, which looked a key up by the id that
     * signed, and rows a 2.3.0 pre-release stored once per key and per subkey
     * of an upload may hold a whole block of several keys, under the id of
     * any key or subkey of it. Such a row stands for
     * its own key only: a row whose id is a subkey's gives that subkey alone,
     * when it may verify, and never its primary key; and no row gives another
     * key of the same block. A row 2.2.21 stores holds one key under the id
     * of its primary key, and gives that key with its subkeys.</p>
     *
     * <p>A row whose id is not 16 upper-case hex digits
     * ({@link #keyedById(String)}) gives no key: 2.2.20 and a 2.3.0
     * pre-release looked a key up only by that spelling of the id, so such a
     * row trusted nothing.</p>
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of the row, 16 upper-case hex digits
     * @return Keys and subkeys fit to verify, by their 64-bit id
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static Map<Long, Signer> keys(final String armored, final String keyIdHex) {
        return ArmoredKey.read(armored, keyIdHex).keys();
    }

    /**
     * What a stored row stands for, as {@link #keys(String, String)} gives
     * it, with the signing subkeys it leaves out for want of a back-signature.
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of the row, 16 upper-case hex digits
     * @return Keys and subkeys fit to verify, and the subkeys left out
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static Read read(final String armored, final String keyIdHex) {
        return ArmoredKey.read(armored, keyIdHex, Revokers.NONE);
    }

    /**
     * What a stored row stands for, as {@link #read(String, String)} gives
     * it, with the keys of its scope as designated revokers beside those of
     * the block.
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of the row, 16 upper-case hex digits
     * @param scope Keys of the scope
     * @return Keys and subkeys fit to verify, and the subkeys left out
     * @throws IllegalArgumentException When armored cannot be read
     */
    static Read read(final String armored, final String keyIdHex, final Revokers scope) {
        if (!ArmoredKey.keyedById(keyIdHex)) {
            return new Read(Map.of(), List.of());
        }
        final Map<Long, Signer> keys = new HashMap<>();
        final Set<Long> unbacked = new LinkedHashSet<>();
        try {
            final long id = Long.parseUnsignedLong(keyIdHex, 16);
            boolean own = false;
            final List<PGPPublicKeyRing> rings =
                ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8));
            final Revokers revokers = scope.with(rings);
            for (final PGPPublicKeyRing ring : rings) {
                if (ring.getPublicKey().getKeyID() == id) {
                    own = true;
                    keys.putAll(ArmoredKey.index(ring, unbacked, revokers));
                }
            }
            if (!own) {
                for (final PGPPublicKeyRing ring : rings) {
                    final Set<Long> left = new HashSet<>();
                    final Signer signer = ArmoredKey.index(ring, left, revokers).get(id);
                    if (signer != null) {
                        keys.put(id, signer);
                    }
                    if (left.contains(id)) {
                        unbacked.add(id);
                    }
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalArgumentException("Stored OpenPGP key cannot be read", err);
        }
        return new Read(
            keys, unbacked.stream().map(ArmoredKey::hex).collect(Collectors.toList())
        );
    }

    /**
     * Whether a stored row is keyed by a key id as 2.2.21 writes one and
     * 2.2.20 and a 2.3.0 pre-release looked one up: 16 upper-case hex digits.
     * A row added by hand under another spelling (lower case, fewer digits,
     * padded) is not.
     *
     * @param keyIdHex Id of the row as stored
     * @return Whether it is spelled as a key id
     */
    public static boolean keyedById(final String keyIdHex) {
        return keyIdHex != null && ArmoredKey.KEY_ID.matcher(keyIdHex).matches();
    }

    /**
     * The ids of every key and subkey a stored row stands for, whether it
     * may sign or not, as 16 upper-case hex digits: the row's own id, and,
     * when a primary key in the row has that id, the ids of its subkeys. A
     * row whose id is a subkey's, or that cannot be read, stands for its own
     * id alone (see {@link #keys(String, String)}).
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of the row, 16 hex digits
     * @return Ids the row stands for
     */
    public static Set<String> ids(final String armored, final String keyIdHex) {
        final Set<String> ids = new HashSet<>();
        ids.add(keyIdHex.toUpperCase(Locale.ROOT));
        List<PGPPublicKeyRing> rings;
        long id;
        try {
            id = Long.parseUnsignedLong(keyIdHex, 16);
            rings = ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8));
        } catch (final IOException | PGPException | RuntimeException err) {
            id = 0L;
            rings = List.of();
        }
        for (final PGPPublicKeyRing ring : rings) {
            if (ring.getPublicKey().getKeyID() == id) {
                for (final PGPPublicKey key : ArmoredKey.list(ring.getPublicKeys())) {
                    ids.add(ArmoredKey.hex(key.getKeyID()));
                }
            }
        }
        return ids;
    }

    /**
     * Whether a stored row has a shape only old rows have, added by hand on
     * 2.2.20 or stored by a 2.3.0 pre-release: its block holds more than one
     * key, or the row's id is not the id of the block's primary key (a row
     * under a subkey's id). A row 2.2.21 stores holds one key under the id of its
     * primary key. A row that cannot be read is not taken for an old one.
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of the row, 16 hex digits
     * @return Whether the row has the old shape
     */
    public static boolean oldShape(final String armored, final String keyIdHex) {
        boolean res;
        try {
            final long id = Long.parseUnsignedLong(keyIdHex, 16);
            final List<PGPPublicKeyRing> rings =
                ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8));
            res = rings.size() > 1
                || rings.size() == 1 && rings.get(0).getPublicKey().getKeyID() != id;
        } catch (final IOException | PGPException | RuntimeException err) {
            res = false;
        }
        return res;
    }

    /**
     * The keys of a stored block that hold a key id, as their primary key or
     * a subkey: the keys a row under that id may stand for. A block that
     * cannot be read holds none.
     *
     * @param armored ASCII-armored public keys as stored
     * @param keyIdHex Id of a key or subkey, 16 hex digits
     * @return Fingerprints of their primary keys, 40 upper-case hex digits
     */
    public static Set<String> owners(final String armored, final String keyIdHex) {
        final Set<String> res = new HashSet<>();
        try {
            final long id = Long.parseUnsignedLong(keyIdHex, 16);
            for (final PGPPublicKeyRing ring
                : ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8))) {
                if (ring.getPublicKey(id) != null) {
                    res.add(ArmoredKey.fingerprint(ring));
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            res.clear();
        }
        return res;
    }

    /**
     * The keys a stored block holds. A block that cannot be read holds none.
     *
     * @param armored ASCII-armored public keys as stored
     * @return Fingerprints of their primary keys, 40 upper-case hex digits
     */
    public static Set<String> fingerprints(final String armored) {
        final Set<String> res = new HashSet<>();
        try {
            for (final PGPPublicKeyRing ring
                : ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8))) {
                res.add(ArmoredKey.fingerprint(ring));
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            res.clear();
        }
        return res;
    }

    /**
     * The keys of a stored block whose primary key is revoked: a key
     * revocation of it verifies, made by the key itself or by a designated
     * revoker whose key is in the block or the scope ({@link Revokers}),
     * whether the row stands for that key or not. A block that cannot be
     * read gives none: its keys verify nothing either.
     *
     * @param armored ASCII-armored public keys as stored
     * @param scope Keys of the scope
     * @return Fingerprints of their primary keys, 40 upper-case hex digits
     */
    static Set<String> revoked(final String armored, final Revokers scope) {
        final Set<String> res = new HashSet<>();
        try {
            final List<PGPPublicKeyRing> rings =
                ArmoredKey.rings(armored.getBytes(StandardCharsets.UTF_8));
            final Revokers revokers = scope.with(rings);
            for (final PGPPublicKeyRing ring : rings) {
                if (ArmoredKey.revoked(ring.getPublicKey(), revokers)) {
                    res.add(ArmoredKey.fingerprint(ring));
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            res.clear();
        }
        return res;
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
     * Fingerprint of the primary key of a key.
     *
     * @param ring The key
     * @return 40 upper-case hex digits
     */
    private static String fingerprint(final PGPPublicKeyRing ring) {
        final StringBuilder hex = new StringBuilder(ArmoredKey.FINGERPRINT * 2);
        for (final byte part : ring.getPublicKey().getFingerprint()) {
            hex.append(String.format(Locale.ROOT, "%02X", part));
        }
        return hex.toString();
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
        return ArmoredKey.fingerprint(this.ring);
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
        return this.usable(Revokers.NONE);
    }

    /**
     * Whether the key may verify a data signature, with the keys of its
     * scope as designated revokers.
     *
     * @param scope Keys of the scope
     * @return Whether the key may verify
     */
    boolean usable(final Revokers scope) {
        return !ArmoredKey.index(
            this.ring, new HashSet<>(), scope.with(List.of(this.ring))
        ).isEmpty();
    }

    /**
     * Whether the primary key is revoked: a key revocation of it verifies,
     * made by the key itself or by a designated revoker whose key is in this
     * key or the scope ({@link Revokers}).
     *
     * @param scope Keys of the scope
     * @return Whether it is revoked
     */
    boolean revoked(final Revokers scope) {
        return ArmoredKey.revoked(this.ring.getPublicKey(), scope.with(List.of(this.ring)));
    }

    /**
     * Whether the key carries a key revocation made by a designated revoker,
     * whether it verifies or not: only the keys of the key's scope can tell
     * ({@link Revokers}).
     *
     * @return Whether it does
     */
    public boolean designatedRevocation() {
        return !Revokers.revocations(this.ring.getPublicKey()).isEmpty();
    }

    /**
     * The subkeys the primary key revoked: a subkey revocation that
     * verifies. Such a subkey verifies nothing, whatever the rest of the key
     * may ({@link #keys(String)}).
     *
     * @return Their ids, as 16 upper-case hex digits
     */
    public Set<String> revokedSubkeys() {
        final PGPPublicKey primary = this.ring.getPublicKey();
        final Set<String> ids = new HashSet<>();
        for (final PGPPublicKey key : ArmoredKey.list(this.ring.getPublicKeys())) {
            if (key.getKeyID() != primary.getKeyID() && SelfSignatures.revoked(primary, key)) {
                ids.add(ArmoredKey.hex(key.getKeyID()));
            }
        }
        return ids;
    }

    /**
     * The designated revokers that made a key revocation of this key and
     * whose keys neither this key nor its scope holds: the revocation cannot
     * be verified and is ignored.
     *
     * @param scope Keys of the scope
     * @return Their fingerprints
     */
    List<String> missingRevokers(final Revokers scope) {
        return scope.with(List.of(this.ring)).missing(this.ring.getPublicKey());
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
     * @param stored ASCII-armored stored copy of this key, read back without
     *  the size limit of given input
     * @return The joined key; empty when the stored copy already has
     *  everything this copy has
     * @throws IllegalStateException When the stored copy cannot be read as
     *  this key: it is not refreshed
     * @throws IllegalArgumentException When the copies cannot be joined
     */
    public Optional<ArmoredKey> refreshes(final String stored) {
        final PGPPublicKeyRing before = this.stored(stored);
        // Encoded before the join: Bouncy Castle's join adds to the user id
        // certifications of its first argument.
        final byte[] was = ArmoredKey.encoded(before);
        final PGPPublicKeyRing joined = ArmoredKey.bounded(ArmoredKey.join(before, this.ring));
        final Optional<ArmoredKey> res;
        if (Arrays.equals(ArmoredKey.encoded(joined), was)) {
            res = Optional.empty();
        } else {
            res = Optional.of(new ArmoredKey(joined));
        }
        return res;
    }

    /**
     * This key as it is to be stored in the place of a stored row: joined
     * with the stored copy when the row holds this key (same fingerprint), so
     * nothing the stored copy carries, a revocation above all, is lost; this
     * key as it is when the row holds another key under the same id.
     *
     * @param fingerprint Fingerprint of the stored row
     * @param stored ASCII-armored stored copy
     * @return The key to store
     * @throws IllegalArgumentException When the row holds this key but its
     *  copy cannot be read, the copies cannot be joined, or the joined key
     *  takes more than {@value #MAX_BYTES} bytes: the row is not replaced
     */
    public ArmoredKey over(final String fingerprint, final String stored) {
        final ArmoredKey res;
        if (this.fingerprint().equalsIgnoreCase(fingerprint)) {
            final PGPPublicKeyRing before;
            try {
                before = this.stored(stored);
            } catch (final IllegalStateException err) {
                throw new IllegalArgumentException(err.getMessage(), err);
            }
            res = new ArmoredKey(ArmoredKey.bounded(ArmoredKey.join(before, this.ring)));
        } else {
            res = this;
        }
        if (!res.fits()) {
            throw new IllegalArgumentException(
                "The OpenPGP public key joined with its stored copy takes more than "
                    + ArmoredKey.MAX_BYTES + " bytes ASCII-armored"
            );
        }
        return res;
    }

    /**
     * The keys of one key that may verify a data signature, noting the
     * subkeys bound to sign that are left out for want of a back-signature.
     *
     * @param ring The key
     * @param unbacked Where the ids of those subkeys are added
     * @param revokers Keys that may be its designated revokers
     * @return Keys and subkeys fit to verify, by their 64-bit id
     */
    private static Map<Long, Signer> index(
        final PGPPublicKeyRing ring, final Set<Long> unbacked, final Revokers revokers
    ) {
        final Map<Long, Signer> keys = new HashMap<>();
        final PGPPublicKey primary = ring.getPublicKey();
        final Optional<SelfSignatures.Self> self = SelfSignatures.self(primary);
        if (self.isPresent() && !ArmoredKey.revoked(primary, revokers)) {
            final long valid = self.get().validSeconds();
            if (self.get().signs()) {
                keys.put(primary.getKeyID(), new Signer(primary, valid));
            }
            final Iterator<PGPPublicKey> iter = ring.getPublicKeys();
            while (iter.hasNext()) {
                final PGPPublicKey key = iter.next();
                if (key.getKeyID() != primary.getKeyID()
                    && !SelfSignatures.revoked(primary, key)) {
                    final Optional<PGPSignature> binding = SelfSignatures.binding(primary, key)
                        .filter(SelfSignatures::signs)
                        .filter(ignored -> SelfSignatures.canSign(key));
                    if (binding.isPresent()) {
                        if (SelfSignatures.crossCertified(binding.get(), primary, key)) {
                            SelfSignatures.within(
                                primary, valid, key, SelfSignatures.validSeconds(binding.get())
                            ).ifPresent(seconds -> keys.put(key.getKeyID(), new Signer(key, seconds)));
                        } else {
                            unbacked.add(key.getKeyID());
                        }
                    }
                }
            }
        }
        return keys;
    }

    /**
     * Whether a primary key is revoked, as {@link #index} reads it: by
     * itself, or by a designated revoker.
     *
     * @param primary Primary key
     * @param revokers Keys that may be its designated revokers
     * @return Whether it is revoked
     */
    private static boolean revoked(final PGPPublicKey primary, final Revokers revokers) {
        return SelfSignatures.revoked(primary) || revokers.revoked(primary);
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
        final List<Long> revokers = new ArrayList<>(1);
        for (final byte[] fpr : SelfSignatures.revokers(primary)) {
            revokers.add(SelfSignatures.keyId(fpr));
        }
        int designated = 0;
        for (final PGPSignature sig : ArmoredKey.list(primary.getKeySignatures())) {
            final int type = sig.getSignatureType();
            final boolean keep;
            if (sig.getKeyID() == primary.getKeyID()) {
                keep = (type == PGPSignature.KEY_REVOCATION || type == PGPSignature.DIRECT_KEY)
                    && SelfSignatures.verifies(sig, primary, null);
            } else {
                keep = type == PGPSignature.KEY_REVOCATION && revokers.contains(sig.getKeyID())
                    && designated < ArmoredKey.MAX_DESIGNATED;
            }
            if (keep && sig.getKeyID() != primary.getKeyID()) {
                designated += 1;
            }
            if (!keep) {
                own = PGPPublicKey.removeCertification(own, sig);
            }
        }
        for (final byte[] id : ArmoredKey.list(primary.getRawUserIDs())) {
            final List<PGPSignature> dropped = new ArrayList<>();
            boolean certified = false;
            for (final PGPSignature sig : ArmoredKey.list(primary.getSignaturesForID(id))) {
                final int type = sig.getSignatureType();
                if (PGPSignature.isCertification(type)
                    && SelfSignatures.certifies(sig, id, primary)) {
                    certified = true;
                } else if (type != PGPSignature.CERTIFICATION_REVOCATION
                    || !SelfSignatures.certifies(sig, id, primary)) {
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
     * Read one public key, keeping only what its primary key verifiably
     * signed, whatever its size.
     *
     * @param data One OpenPGP public key, ASCII-armored or binary
     * @return The key
     * @throws IllegalArgumentException When data is not exactly one v4 public key
     */
    private static ArmoredKey read(final byte[] data) {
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
        try {
            return new ArmoredKey(ArmoredKey.kept(rings.get(0)));
        } catch (final PGPException | RuntimeException err) {
            throw new IllegalArgumentException("The OpenPGP public key cannot be read", err);
        }
    }

    /**
     * The stored copy of this key, read back without the size limit of given
     * input: a copy stored before the limit, or grown by a join, is still
     * this key and keeps what it carries. A row added by hand on 2.2.20, or
     * stored by a 2.3.0 pre-release, may hold other keys beside this one;
     * only this key is taken from it.
     *
     * @param stored ASCII-armored stored copy
     * @return The stored copy, as kept
     * @throws IllegalStateException When it cannot be read, or does not hold
     *  this primary key exactly once
     */
    private PGPPublicKeyRing stored(final String stored) {
        final byte[] own = this.ring.getPublicKey().getFingerprint();
        final List<PGPPublicKeyRing> mine = new ArrayList<>(1);
        try {
            for (final PGPPublicKeyRing candidate
                : ArmoredKey.rings(stored.getBytes(StandardCharsets.UTF_8))) {
                if (Arrays.equals(candidate.getPublicKey().getFingerprint(), own)) {
                    mine.add(candidate);
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            throw new IllegalStateException(
                "The stored copy of key " + this.keyIdHex() + " cannot be read", err
            );
        }
        if (mine.size() != 1) {
            throw new IllegalStateException(
                "The stored copy of key " + this.keyIdHex() + " is another key"
            );
        }
        try {
            return ArmoredKey.kept(mine.get(0));
        } catch (final PGPException | RuntimeException err) {
            throw new IllegalStateException(
                "The stored copy of key " + this.keyIdHex() + " cannot be read", err
            );
        }
    }

    /**
     * A joined key with at most {@value #MAX_DESIGNATED} key revocations by
     * designated revokers: the first ones, those of the stored copy before
     * those a copy offered later adds. Both copies hold only what
     * {@link #kept} keeps, so every key revocation made by another key is
     * one of a designated revoker.
     *
     * @param ring Joined key
     * @return The key, bounded
     */
    private static PGPPublicKeyRing bounded(final PGPPublicKeyRing ring) {
        final PGPPublicKey primary = ring.getPublicKey();
        PGPPublicKey own = primary;
        int designated = 0;
        for (final PGPSignature sig : Revokers.revocations(primary)) {
            designated += 1;
            if (designated > ArmoredKey.MAX_DESIGNATED) {
                own = PGPPublicKey.removeCertification(own, sig);
            }
        }
        final PGPPublicKeyRing res;
        if (designated > ArmoredKey.MAX_DESIGNATED) {
            res = PGPPublicKeyRing.insertPublicKey(ring, own);
        } else {
            res = ring;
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
    static List<PGPPublicKeyRing> rings(final byte[] data)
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
