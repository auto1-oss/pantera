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

import com.auto1.pantera.http.log.EcsLogger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.bouncycastle.openpgp.PGPPublicKey;

/**
 * What one scope of a {@link ScopedKeyring} holds, read at one moment: its
 * keys, indexed by the id of every key and subkey, and its mark. Only keys in
 * state {@code trusted} are handed out for verification; a pending key, or a
 * subkey of one, is only ever {@link ScopedKeyring.Trust#PENDING}.
 *
 * @since 2.2.21
 */
public final class ScopeSnapshot {

    /**
     * State of a trusted key.
     */
    public static final String TRUSTED = "trusted";

    /**
     * State of a pending key.
     */
    public static final String PENDING = "pending";

    /**
     * Keys already reported for signing subkeys without their back-signature
     * in this process: scope, fingerprint and subkeys. A scope is read again
     * after each change and every cache period; the WARN is given once.
     */
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();

    /**
     * Trusted keys of the scope.
     */
    private final List<ScopedKeyring.ScopedKey> keys;

    /**
     * Trusted keys and subkeys by key id, with their primary keys.
     */
    private final Map<Long, ArmoredKey.Signer> trusted;

    /**
     * Ids of pending keys and subkeys.
     */
    private final Set<Long> pending;

    /**
     * Mark of the scope.
     */
    private final ScopedKeyring.Mark mark;

    /**
     * Ctor.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param mark Mark of the scope
     */
    public ScopeSnapshot(final List<ScopedKeyring.ScopedKey> rows, final ScopedKeyring.Mark mark) {
        this.keys = rows.stream()
            .filter(row -> ScopeSnapshot.TRUSTED.equals(row.state()))
            .sorted(Comparator.comparing(ScopedKeyring.ScopedKey::keyIdHex))
            .collect(Collectors.toUnmodifiableList());
        this.trusted = new HashMap<>();
        this.pending = new HashSet<>();
        final Revokers revokers = Revokers.rows(rows);
        for (final ScopedKeyring.ScopedKey row : rows) {
            final Map<Long, ArmoredKey.Signer> parsed = ScopeSnapshot.parsed(row, revokers);
            if (ScopeSnapshot.TRUSTED.equals(row.state())) {
                this.trusted.putAll(parsed);
            } else {
                this.pending.addAll(parsed.keySet());
            }
        }
        this.mark = mark;
    }

    /**
     * What the scope says about a key.
     *
     * @param keyId Id of a key or subkey
     * @return Trust of the key
     */
    public ScopedKeyring.Trust trust(final long keyId) {
        final ScopedKeyring.Trust res;
        if (this.trusted.containsKey(keyId)) {
            res = ScopedKeyring.Trust.TRUSTED;
        } else if (this.pending.contains(keyId)) {
            res = ScopedKeyring.Trust.PENDING;
        } else {
            res = ScopedKeyring.Trust.UNKNOWN;
        }
        return res;
    }

    /**
     * A trusted key or subkey.
     *
     * @param keyId Id of the key or subkey
     * @return The key, when the scope trusts it
     */
    public Optional<PGPPublicKey> trustedKey(final long keyId) {
        return Optional.ofNullable(this.trusted.get(keyId)).map(ArmoredKey.Signer::key);
    }

    /**
     * How long a trusted key or subkey is valid, as decided when the scope
     * was read.
     *
     * @param keyId Id of the key or subkey
     * @return Seconds, zero for ever; empty when the scope does not trust it
     */
    public OptionalLong validSeconds(final long keyId) {
        final ArmoredKey.Signer signer = this.trusted.get(keyId);
        final OptionalLong res;
        if (signer == null) {
            res = OptionalLong.empty();
        } else {
            res = OptionalLong.of(signer.validSeconds());
        }
        return res;
    }

    /**
     * The trusted keys of a scope as a {@link KeyringStore}, reading the
     * scope as it is on every lookup.
     *
     * @param snapshot What the scope holds now
     * @return Trusted keys, with how long each is valid
     */
    public static KeyringStore store(final Supplier<ScopeSnapshot> snapshot) {
        return new KeyringStore() {
            @Override
            public Optional<PGPPublicKey> findByKeyId(final long keyId) {
                return snapshot.get().trustedKey(keyId);
            }

            @Override
            public OptionalLong validSeconds(final long keyId) {
                return snapshot.get().validSeconds(keyId);
            }
        };
    }

    /**
     * The stored copy of a key with what an offered copy adds to it
     * ({@link ArmoredKey#refreshes(String)}), when that fits in the store. A
     * joined key over {@value ArmoredKey#MAX_BYTES} bytes is not stored; it
     * is logged ({@code pgp_key_too_large}) and the stored copy is kept. A
     * stored copy that cannot be read as the key is kept as it is, logged
     * ({@code pgp_key_refresh}, failure).
     *
     * @param scope Scope, in lower case
     * @param offered The offered copy
     * @param stored ASCII-armored stored copy
     * @return The key to store, when the offer changes the stored copy
     */
    public static Optional<ArmoredKey> refresh(
        final String scope, final ArmoredKey offered, final String stored
    ) {
        Optional<ArmoredKey> joined;
        try {
            joined = offered.refreshes(stored);
        } catch (final IllegalStateException err) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "The stored copy of a PGP key cannot be read and is not refreshed by the"
                        + " copy offered; it is kept as it is: scope " + scope
                        + ", key " + offered.keyIdHex()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_refresh")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
            joined = Optional.empty();
        }
        final Optional<ArmoredKey> res;
        if (joined.isPresent() && !joined.get().fits()) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "An offered copy of a stored PGP key is not joined with it: together they"
                        + " take more than " + ArmoredKey.MAX_BYTES + " bytes; the stored copy"
                        + " is kept: scope " + scope + ", key " + offered.keyIdHex()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_too_large")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
            res = Optional.empty();
        } else {
            res = joined;
        }
        return res;
    }

    /**
     * The trusted keys.
     *
     * @return Trusted keys, ordered by key id
     */
    public List<ScopedKeyring.ScopedKey> trustedKeys() {
        return this.keys;
    }

    /**
     * The mark of the scope.
     *
     * @return Mark
     */
    public ScopedKeyring.Mark mark() {
        return this.mark;
    }

    /**
     * What an offer of a key comes to, given the key the scope holds under
     * its id. A different key under the same 64-bit id (a collision) is not
     * stored and never trusted: only the stored key can be. A collision is
     * logged.
     *
     * @param scope Scope, in lower case
     * @param state State of the stored key
     * @param fingerprint Fingerprint of the stored key
     * @param offered The offered key
     * @return {@link ScopedKeyring.Trust#TRUSTED} when the stored key is the
     *  offered one and trusted, {@link ScopedKeyring.Trust#PENDING} otherwise
     */
    public static ScopedKeyring.Trust offered(
        final String scope, final String state, final String fingerprint,
        final ArmoredKey offered
    ) {
        final boolean same = offered.fingerprint().equalsIgnoreCase(fingerprint);
        if (!same) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "A different PGP key arrived under the id of a stored key and is not trusted:"
                        + " scope " + scope + ", key " + offered.keyIdHex()
                        + ", stored fingerprint " + fingerprint
                        + ", offered fingerprint " + offered.fingerprint()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_id_collision")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
        final ScopedKeyring.Trust res;
        if (same && ScopeSnapshot.TRUSTED.equals(state)) {
            res = ScopedKeyring.Trust.TRUSTED;
        } else {
            res = ScopedKeyring.Trust.PENDING;
        }
        return res;
    }

    /**
     * Log that an offered key that may not sign was stored as pending: it is
     * never pinned on first use, and only an admin can trust it.
     *
     * @param scope Scope, in lower case
     * @param key The offered key
     * @param requestedFor What asked for the key
     */
    public static void unusable(
        final String scope, final ArmoredKey key, final String requestedFor
    ) {
        EcsLogger.warn("com.auto1.pantera.security.pgp")
            .message(
                "An offered PGP key has no key that may sign (revoked, no valid user id, no"
                    + " signing key, or signing subkeys without their back-signature) and is"
                    + " stored as pending,"
                    + " never pinned: scope " + scope
                    + ", key " + key.keyIdHex() + ", fingerprint " + key.fingerprint()
                    + ", requested for " + requestedFor
            )
            .eventCategory("configuration")
            .eventAction("pgp_key_unusable")
            .eventOutcome("failure")
            .field("log.source", "application")
            .log();
    }

    /**
     * Whether a key may verify a data signature in a scope
     * ({@link ArmoredKey#usable()}), a key revocation by a designated
     * revoker counting when it verifies with the revoker's key from the
     * scope ({@link Revokers}).
     *
     * @param key The key
     * @param rows Every stored key of the scope; only read when the key
     *  carries a key revocation by a designated revoker
     *  ({@link ArmoredKey#designatedRevocation()})
     * @return Whether the key may verify
     */
    public static boolean usable(final ArmoredKey key, final List<ScopedKeyring.ScopedKey> rows) {
        final boolean res;
        if (key.designatedRevocation()) {
            res = key.usable(Revokers.rows(rows));
        } else {
            res = key.usable();
        }
        return res;
    }

    /**
     * The state a key an admin adds is stored with: trusted, unless the
     * scope holds the same key (same fingerprint) and the key, joined with
     * the stored copy, verifies nothing; then the row keeps its state, so a
     * pending key does not become trusted by taking a revocation.
     *
     * @param state State of the stored row, or null when there is none
     * @param fingerprint Fingerprint of the stored row, or null
     * @param key The key as it is to be stored, joined with the stored copy
     * @param rows Every stored key of the scope; only read when the key
     *  carries a key revocation by a designated revoker
     * @return State to store
     */
    public static String added(
        final String state, final String fingerprint, final ArmoredKey key,
        final List<ScopedKeyring.ScopedKey> rows
    ) {
        final String res;
        if (state != null && key.fingerprint().equalsIgnoreCase(fingerprint)
            && !ScopeSnapshot.usable(key, rows)) {
            res = state;
        } else {
            res = ScopeSnapshot.TRUSTED;
        }
        return res;
    }

    /**
     * Whether stored armored keys hold a key that may verify a data
     * signature in a scope ({@link ArmoredKey#usable(String)}), a key
     * revocation by a designated revoker counting when it verifies with the
     * revoker's key from the block or the scope.
     *
     * @param armored ASCII-armored public keys as stored
     * @param rows Every stored key of the scope
     * @return Whether one of the keys may verify
     * @throws IllegalArgumentException When armored cannot be read
     */
    public static boolean usable(final String armored, final List<ScopedKeyring.ScopedKey> rows) {
        return !ArmoredKey.keys(armored, Revokers.rows(rows)).isEmpty();
    }

    /**
     * Log, when a key is stored or changed, the key revocations by its
     * designated revokers that cannot be verified: the scope holds no key of
     * the revoker. Such a revocation is ignored, as GnuPG ignores it
     * ({@code key ... may be revoked: revocation key ... not present}), until
     * the revoker's key is stored in the scope; then it revokes the key.
     * Logged {@code pgp_key_revocation}, reason
     * {@code revocation_key_missing}.
     *
     * @param scope Scope, in lower case
     * @param key The key as stored
     * @param rows Every stored key of the scope; only read when the key
     *  carries a key revocation by a designated revoker
     */
    public static void revocations(
        final String scope, final ArmoredKey key, final List<ScopedKeyring.ScopedKey> rows
    ) {
        if (key.designatedRevocation()) {
            final List<String> missing = key.missingRevokers(Revokers.rows(rows));
            if (!missing.isEmpty()) {
                EcsLogger.warn("com.auto1.pantera.security.pgp")
                    .message(
                        "A PGP key carries a revocation by a designated revoker whose key the"
                            + " scope does not hold; the revocation is ignored until that key"
                            + " is added to the scope, and the key may be revoked: scope "
                            + scope + ", key " + key.keyIdHex() + ", fingerprint "
                            + key.fingerprint() + ", revoker " + String.join(", ", missing)
                    )
                    .eventCategory("configuration")
                    .eventAction("pgp_key_revocation")
                    .eventOutcome("failure")
                    .field("event.reason", "revocation_key_missing")
                    .field("log.source", "application")
                    .log();
            }
        }
    }

    /**
     * Log that a stored key took what a copy offered later adds to it: a new
     * subkey, a later expiry or a revocation. A key that may no longer sign
     * after it is logged as unusable.
     *
     * @param scope Scope, in lower case
     * @param key The stored key as it is now
     * @param state State of the stored key, which the refresh keeps
     * @param rows Every stored key of the scope; only read when the key
     *  carries a key revocation by a designated revoker
     */
    public static void refreshed(
        final String scope, final ArmoredKey key, final String state,
        final List<ScopedKeyring.ScopedKey> rows
    ) {
        final String what = "scope " + scope + ", key " + key.keyIdHex() + ", state " + state;
        if (ScopeSnapshot.usable(key, rows)) {
            EcsLogger.info("com.auto1.pantera.security.pgp")
                .message(
                    "A stored PGP key took the certifications of a copy offered later: " + what
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_refresh")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "A stored PGP key took the certifications of a copy offered later and has"
                        + " no key that may sign any more (revoked, or no valid user id): " + what
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_unusable")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Log that a stored key verifies nothing any more because an admin
     * added a copy of it: the copy, joined with the stored one, brought a
     * revocation (of the key, of its user ids, or by a designated revoker)
     * or newer self-signatures that let no key sign. Logged
     * {@code pgp_key_refresh} at INFO, as an admin asked for it.
     *
     * @param scope Scope, in lower case
     * @param keyIdHex Id of the key
     * @param state State of its row
     * @param actor Admin who added the copy
     */
    public static void stopped(
        final String scope, final String keyIdHex, final String state, final String actor
    ) {
        EcsLogger.info("com.auto1.pantera.security.pgp")
            .message(
                "A stored PGP key took the signatures of a copy an admin added and verifies"
                    + " nothing any more (revoked, no valid user id, or no key that may sign):"
                    + " scope " + scope + ", key " + keyIdHex + ", state " + state
            )
            .eventCategory("configuration")
            .eventAction("pgp_key_refresh")
            .eventOutcome("success")
            .field("user.name", actor)
            .field("log.source", "application")
            .log();
    }

    /**
     * The rows that go when a key is dropped from a scope: its own row, and
     * the rows stored before 2.2.21 ({@link ArmoredKey#oldShape}) that share
     * a key or subkey with it ({@link ArmoredKey#ids(String, String)}). For
     * a key 2.2.20 operators added by hand once per key and per subkey,
     * dropping the primary key's row drops its subkeys' rows, and dropping a
     * subkey's row drops the primary key's row, which trusts that subkey
     * too, so nothing left trusts a key of the dropped row.
     *
     * <p>Two rows that each hold one key under the id of its primary key
     * never take each other down, whatever ids they share: anyone can
     * publish a key that binds another key's public subkey, and dropping
     * such a key must not drop the other one. For the same reason a row is
     * taken along only when its block holds a key the dropped row stands
     * for (same fingerprint, {@link ArmoredKey#owners}): dropping a key
     * that binds another key's subkey leaves the other key's old row under
     * that subkey's id.</p>
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param keyIdHex Id of the dropped key, 16 hex digits
     * @return Ids of the rows to remove, as stored, in order; empty when the
     *  scope does not hold the key
     */
    public static List<String> dropped(
        final List<ScopedKeyring.ScopedKey> rows, final String keyIdHex
    ) {
        final Optional<ScopedKeyring.ScopedKey> target = rows.stream()
            .filter(row -> row.keyIdHex().equalsIgnoreCase(keyIdHex))
            .findFirst();
        final List<String> res;
        if (target.isPresent()) {
            final ScopedKeyring.ScopedKey named = target.get();
            final Set<String> gone = ArmoredKey.ids(named.armored(), named.keyIdHex());
            final Set<String> owners = ArmoredKey.owners(named.armored(), named.keyIdHex());
            final boolean old = ArmoredKey.oldShape(named.armored(), named.keyIdHex());
            res = rows.stream()
                .filter(
                    row -> row.keyIdHex().equalsIgnoreCase(named.keyIdHex())
                        || (old || ArmoredKey.oldShape(row.armored(), row.keyIdHex()))
                        && !Collections.disjoint(ArmoredKey.ids(row.armored(), row.keyIdHex()), gone)
                        && !Collections.disjoint(ArmoredKey.fingerprints(row.armored()), owners)
                )
                .map(ScopedKeyring.ScopedKey::keyIdHex)
                .sorted()
                .collect(Collectors.toUnmodifiableList());
        } else {
            res = List.of();
        }
        return res;
    }

    /**
     * The rows stored before 2.2.21 ({@link ArmoredKey#oldShape}) that
     * share a key or subkey with a key, as {@link #dropped} takes them along
     * when the key's own row is dropped: rows under the id of one of its
     * subkeys, for a key 2.2.20 operators added once per key and per subkey.
     * The key's own row, under its primary key's id, is not one of them.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param key The key
     * @return Ids of the rows, as stored, in order
     */
    public static List<String> oldRows(
        final List<ScopedKeyring.ScopedKey> rows, final ArmoredKey key
    ) {
        return ScopeSnapshot.oldRows(rows, key, ArmoredKey.ids(key.armored(), key.keyIdHex()));
    }

    /**
     * The old rows ({@link ArmoredKey#oldShape}) of a key that stand for one
     * of some ids ({@link ArmoredKey#ids(String, String)}), but for the key's
     * own row. An old row is the key's only when its block holds the key
     * (same fingerprint, {@link ArmoredKey#fingerprints}): anyone can publish
     * a key that binds another key's public subkey, and the other key's old
     * row under that subkey's id is not that key's.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param key The key
     * @param ids Ids of the key and subkeys the rows are looked up for
     * @return Ids of the rows, as stored, in order
     */
    private static List<String> oldRows(
        final List<ScopedKeyring.ScopedKey> rows, final ArmoredKey key, final Set<String> ids
    ) {
        return rows.stream()
            .filter(row -> !row.keyIdHex().equalsIgnoreCase(key.keyIdHex()))
            .filter(row -> ArmoredKey.oldShape(row.armored(), row.keyIdHex()))
            .filter(
                row -> !Collections.disjoint(ArmoredKey.ids(row.armored(), row.keyIdHex()), ids)
            )
            .filter(row -> ArmoredKey.fingerprints(row.armored()).contains(key.fingerprint()))
            .map(ScopedKeyring.ScopedKey::keyIdHex)
            .sorted()
            .collect(Collectors.toUnmodifiableList());
    }

    /**
     * The old rows ({@link #oldRows}) an admin's add drops, so that none of
     * them keeps trusting a key or subkey the stored key no longer lets
     * verify: every old row of a key that, as stored, verifies nothing, and,
     * for a key that may sign, the old rows of the subkeys it revoked
     * ({@link ArmoredKey#revokedSubkeys()}). A key that may sign and revoked
     * no subkey keeps them.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param key The key as it is to be stored, joined with the stored copy
     * @return Ids of the rows to drop, as stored, in order
     */
    public static List<String> retired(
        final List<ScopedKeyring.ScopedKey> rows, final ArmoredKey key
    ) {
        final List<String> res;
        if (ScopeSnapshot.usable(key, rows)) {
            res = ScopeSnapshot.oldRows(rows, key, key.revokedSubkeys());
        } else {
            res = ScopeSnapshot.oldRows(rows, key);
        }
        return res;
    }

    /**
     * Log that an admin's add dropped old rows of a key ({@link #retired}):
     * {@code pgp_key_drop}, as a drop that takes old rows along is logged.
     *
     * @param scope Scope, in lower case
     * @param keyIdHex Id of the key
     * @param rows Ids of the old rows dropped
     * @param actor Admin who added the copy
     */
    public static void retiredRows(
        final String scope, final String keyIdHex, final List<String> rows, final String actor
    ) {
        if (!rows.isEmpty()) {
            EcsLogger.info("com.auto1.pantera.security.pgp")
                .message(
                    "An admin added a copy of a PGP key after which the key verifies nothing"
                        + " or a subkey of it is revoked, and the rows stored before 2.2.21 that"
                        + " trusted them are dropped: scope " + scope + ", key " + keyIdHex
                        + ", rows " + String.join(", ", rows)
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_drop")
                .eventOutcome("success")
                .field("user.name", actor)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Whether a scope trusts a key, or a subkey of it, through the rows that
     * hold the key: its own row, under its primary key's id with its
     * fingerprint, and its old rows ({@link #oldRows}). A row of another key
     * that binds a subkey of it, as anyone can publish, does not count.
     *
     * @param rows Every stored key of the scope, trusted or pending
     * @param key The key
     * @return Whether one of those rows is trusted and lets a key verify
     */
    public static boolean trusts(
        final List<ScopedKeyring.ScopedKey> rows, final ArmoredKey key
    ) {
        final List<ScopedKeyring.ScopedKey> own = rows.stream()
            .filter(row -> row.keyIdHex().equalsIgnoreCase(key.keyIdHex()))
            .filter(row -> key.fingerprint().equalsIgnoreCase(row.fingerprint()))
            .collect(Collectors.toList());
        final Set<String> ids = new HashSet<>(ArmoredKey.ids(key.armored(), key.keyIdHex()));
        own.forEach(row -> ids.addAll(ArmoredKey.ids(row.armored(), row.keyIdHex())));
        final Set<String> held = new HashSet<>(ScopeSnapshot.oldRows(rows, key, ids));
        own.forEach(row -> held.add(row.keyIdHex()));
        final Revokers revokers = Revokers.rows(rows);
        return rows.stream()
            .filter(row -> ScopeSnapshot.TRUSTED.equals(row.state()))
            .filter(row -> held.contains(row.keyIdHex()))
            .anyMatch(row -> !ScopeSnapshot.parsed(row, revokers).isEmpty());
    }

    /**
     * Refuse a change of a scope that would let a revoked key verify: a
     * change never un-revokes. Both keyrings call it for an admin's add (the
     * join, and the old rows it drops) and for a drop, inside the lock or
     * the transaction of the change, before anything is changed.
     *
     * <p>A key is revoked when a key revocation of its primary key verifies
     * ({@link ArmoredKey#revoked(String, Revokers)}) in a row of the scope
     * before the change, or, for an add, in the copy added, checked with
     * the keys of the scope and of the copy. After the change, a key the
     * copy revokes may verify nothing, and a key revoked in the scope
     * nothing it did not verify before: neither through its primary key nor
     * through a subkey. A key verifies through the trusted rows that hold it
     * ({@link ArmoredKey#owners}). So, while a key a designated revoker
     * revoked has rows, no change takes out the only copy the scope holds
     * of the revoker's key: not a drop of its row, not an add that drops
     * old rows, and not an add over a row that holds it beside the added
     * key, which keeps the added key alone ({@link ArmoredKey#over}).</p>
     *
     * @param scope Scope, in lower case
     * @param key Id of the key the change adds or drops
     * @param rows Every stored key of the scope before the change
     * @param gone Ids of the rows the change removes, as stored
     * @param row The row an add stores, in place of any row under its id;
     *  null for a drop
     * @param copy The copy an add was given, before the join; null for a
     *  drop
     * @throws ScopedKeyring.Widening When the change would let a revoked key
     *  verify; it names the keys, and the rows that hold them, to drop
     *  first, in an order in which each drop goes through
     */
    public static void keepRevoked(
        final String scope, final String key, final List<ScopedKeyring.ScopedKey> rows,
        final List<String> gone, final ScopedKeyring.ScopedKey row, final ArmoredKey copy
    ) {
        if (!gone.isEmpty() || row != null) {
            final List<String> keys =
                ScopeSnapshot.unrevoked(rows, ScopeSnapshot.changed(rows, gone, row), copy);
            if (!keys.isEmpty()) {
                throw new ScopedKeyring.Widening(
                    scope, key,
                    keys.stream().map(ScopeSnapshot::keyId).sorted()
                        .collect(Collectors.toUnmodifiableList()),
                    ScopeSnapshot.first(rows, keys)
                );
            }
        }
    }

    /**
     * The revoked keys a change would let verify ({@link #keepRevoked}).
     *
     * @param before Every stored key of the scope before the change
     * @param after Every stored key of the scope as the change leaves it
     * @param copy The copy an add was given, or null
     * @return Fingerprints of their primary keys, in order
     */
    private static List<String> unrevoked(
        final List<ScopedKeyring.ScopedKey> before, final List<ScopedKeyring.ScopedKey> after,
        final ArmoredKey copy
    ) {
        final Revokers revokers = Revokers.rows(before);
        final Set<String> revoked = new HashSet<>();
        before.forEach(row -> revoked.addAll(ArmoredKey.revoked(row.armored(), revokers)));
        final Set<String> brought = new HashSet<>();
        if (copy != null && copy.revoked(revokers)) {
            brought.add(copy.fingerprint());
        }
        final List<String> res;
        if (revoked.isEmpty() && brought.isEmpty()) {
            res = List.of();
        } else {
            final Map<String, Set<Long>> was = ScopeSnapshot.verifying(before);
            res = ScopeSnapshot.verifying(after).entrySet().stream()
                .filter(
                    now -> brought.contains(now.getKey())
                        || revoked.contains(now.getKey())
                        && !was.getOrDefault(now.getKey(), Set.of()).containsAll(now.getValue())
                )
                .map(Map.Entry::getKey)
                .sorted()
                .collect(Collectors.toUnmodifiableList());
        }
        return res;
    }

    /**
     * The keys and subkeys each key of a scope lets verify, through the
     * trusted rows that hold it ({@link ArmoredKey#owners}), read with the
     * keys of the scope as designated revokers. A row whose block holds its
     * id in two keys counts for both. Nothing is logged: the scope logs
     * what it cannot read when it is read to verify.
     *
     * @param rows Every stored key of the scope
     * @return Ids of the keys and subkeys, by the fingerprint of their key
     */
    private static Map<String, Set<Long>> verifying(final List<ScopedKeyring.ScopedKey> rows) {
        final Revokers revokers = Revokers.rows(rows);
        final Map<String, Set<Long>> res = new HashMap<>();
        for (final ScopedKeyring.ScopedKey row : rows) {
            if (ScopeSnapshot.TRUSTED.equals(row.state())) {
                Set<Long> ids;
                try {
                    ids = ArmoredKey.read(row.armored(), row.keyIdHex(), revokers).keys().keySet();
                } catch (final IllegalArgumentException err) {
                    ids = Set.of();
                }
                if (!ids.isEmpty()) {
                    for (final String owner : ArmoredKey.owners(row.armored(), row.keyIdHex())) {
                        res.computeIfAbsent(owner, any -> new HashSet<>()).addAll(ids);
                    }
                }
            }
        }
        return res;
    }

    /**
     * The rows of a scope as a change leaves them.
     *
     * @param rows Every stored key of the scope before the change
     * @param gone Ids of the rows the change removes, as stored
     * @param row The row an add stores, in place of any row under its id;
     *  null for a drop
     * @return Every stored key of the scope after the change
     */
    private static List<ScopedKeyring.ScopedKey> changed(
        final List<ScopedKeyring.ScopedKey> rows, final List<String> gone,
        final ScopedKeyring.ScopedKey row
    ) {
        final List<ScopedKeyring.ScopedKey> res = rows.stream()
            .filter(stored -> !gone.contains(stored.keyIdHex()))
            .filter(stored -> row == null || !stored.keyIdHex().equals(row.keyIdHex()))
            .collect(Collectors.toCollection(ArrayList::new));
        if (row != null) {
            res.add(row);
        }
        return res;
    }

    /**
     * The rows to drop before a refused change: every row, trusted or
     * pending, that holds one of the revoked keys ({@link ArmoredKey#owners}),
     * less those a drop of an earlier one takes along ({@link #dropped}), in
     * an order in which each drop goes through. A row whose drop would let
     * a revoked key verify, such as one that holds a key's designated
     * revoker, comes after the rows of the key it revoked.
     *
     * @param rows Every stored key of the scope
     * @param keys Fingerprints of the revoked keys
     * @return Ids of the rows, as stored, in order
     */
    private static List<String> first(
        final List<ScopedKeyring.ScopedKey> rows, final List<String> keys
    ) {
        final List<ScopedKeyring.ScopedKey> left = new ArrayList<>(rows);
        final List<String> todo = rows.stream()
            .filter(
                row -> !Collections.disjoint(
                    ArmoredKey.owners(row.armored(), row.keyIdHex()), keys
                )
            )
            .map(ScopedKeyring.ScopedKey::keyIdHex)
            .sorted()
            .collect(Collectors.toCollection(ArrayList::new));
        final List<String> res = new ArrayList<>(todo.size());
        while (!todo.isEmpty()) {
            final String next = todo.stream()
                .filter(
                    id -> ScopeSnapshot.unrevoked(
                        left, ScopeSnapshot.changed(left, ScopeSnapshot.dropped(left, id), null),
                        null
                    ).isEmpty()
                )
                .findFirst()
                .orElse(todo.get(0));
            final List<String> gone = ScopeSnapshot.dropped(left, next);
            res.add(next);
            left.removeIf(row -> gone.contains(row.keyIdHex()));
            todo.removeAll(gone);
            todo.remove(next);
        }
        return res;
    }

    /**
     * The id of a key from the fingerprint of its primary key: the last 16
     * hex digits of a v4 fingerprint, the first 16 of a longer one (v5, v6).
     *
     * @param fingerprint Fingerprint, upper-case hex digits
     * @return Key id, 16 upper-case hex digits
     */
    private static String keyId(final String fingerprint) {
        final String res;
        if (fingerprint.length() == 40) {
            res = fingerprint.substring(24);
        } else {
            res = fingerprint.substring(0, 16);
        }
        return res;
    }

    /**
     * Whether removing rows would leave a scope without the trusted keys it
     * holds: a trusted row is among them and no trusted row stays. A scope
     * without a trusted key pins the next key offered on first use.
     *
     * @param rows Every stored key of the scope
     * @param gone Ids of the rows a drop would remove ({@link #dropped})
     * @return Whether the drop would remove the last trusted key
     */
    public static boolean lastTrusted(
        final List<ScopedKeyring.ScopedKey> rows, final List<String> gone
    ) {
        final List<ScopedKeyring.ScopedKey> trusted = rows.stream()
            .filter(row -> ScopeSnapshot.TRUSTED.equals(row.state()))
            .collect(Collectors.toList());
        return trusted.stream().anyMatch(row -> gone.contains(row.keyIdHex()))
            && trusted.stream().allMatch(row -> gone.contains(row.keyIdHex()));
    }

    /**
     * Log that dropping a key removed more rows than its own
     * ({@link #dropped(List, String)}): {@code pgp_key_drop}.
     *
     * @param scope Scope, in lower case
     * @param keyIdHex Id of the dropped key
     * @param rows Ids of every row removed
     */
    public static void droppedRows(
        final String scope, final String keyIdHex, final List<String> rows
    ) {
        if (rows.size() > 1) {
            EcsLogger.info("com.auto1.pantera.security.pgp")
                .message(
                    "Dropping a PGP key also dropped the rows stored before 2.2.21 for its keys"
                        + " and subkeys: scope " + scope + ", key " + keyIdHex
                        + ", rows " + String.join(", ", rows)
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_drop")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Keys and subkeys a stored key stands for
     * ({@link ArmoredKey#keys(String, String)}). A stored key that cannot be
     * read, or whose row is not keyed by 16 upper-case hex digits
     * ({@link ArmoredKey#keyedById(String)}), stands for no key: it is logged
     * and verifies nothing. A stored key whose subkeys bound to sign carry no
     * back-signature keeps its other keys; the subkeys left out are logged
     * once for each read of the row.
     *
     * <p>A key revocation by a designated revoker counts when it verifies
     * with the revoker's key from the row's block or from any row of the
     * scope, trusted or pending ({@link Revokers}).</p>
     *
     * @param row Stored key
     * @param revokers Keys of the scope
     * @return Keys and subkeys by id
     */
    private static Map<Long, ArmoredKey.Signer> parsed(
        final ScopedKeyring.ScopedKey row, final Revokers revokers
    ) {
        if (!ArmoredKey.keyedById(row.keyIdHex())) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "Stored PGP key row is not keyed by 16 upper-case hex digits and trusts no"
                        + " key: scope " + row.scope() + ", key '" + row.keyIdHex() + "'"
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_read")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
            return Map.of();
        }
        Map<Long, ArmoredKey.Signer> res;
        try {
            final ArmoredKey.Read read = ArmoredKey.read(row.armored(), row.keyIdHex(), revokers);
            ScopeSnapshot.unbacked(row, read.unbacked());
            res = read.keys();
        } catch (final IllegalArgumentException err) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "Stored PGP key cannot be read and is ignored: scope " + row.scope()
                        + ", key " + row.keyIdHex()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_read")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
            res = Map.of();
        }
        return res;
    }

    /**
     * Log the subkeys bound to sign that a stored key leaves out because
     * their bindings carry no back-signature of the subkey that verifies.
     * Anyone can bind another key's public signing subkey to a primary key
     * of their own; only the subkey's back-signature shows it belongs there.
     * A current GnuPG writes one for every subkey that may sign. A key is
     * reported once per process for the same scope, fingerprint and
     * subkeys, not on every read of the scope.
     *
     * @param row Stored key
     * @param subkeys Ids of the subkeys left out
     */
    private static void unbacked(final ScopedKeyring.ScopedKey row, final List<String> subkeys) {
        if (!subkeys.isEmpty() && ScopeSnapshot.REPORTED.add(
            String.join("|", row.scope(), row.fingerprint(), String.join(",", subkeys))
        )) {
            EcsLogger.warn("com.auto1.pantera.security.pgp")
                .message(
                    "Stored PGP key binds signing subkeys without their back-signature; they"
                        + " verify nothing, its other keys still do. Exporting again does not"
                        + " add one: the owner of the subkey's private key runs"
                        + " 'gpg --edit-key <key>', 'cross-certify', 'save', exports the key and"
                        + " adds it again (for a publisher's key, ask the publisher): scope "
                        + row.scope() + ", key " + row.keyIdHex()
                        + ", subkeys " + String.join(", ", subkeys)
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_read")
                .eventOutcome("failure")
                .field("event.reason", "subkey_not_cross_certified")
                .field("log.source", "application")
                .log();
        }
    }
}
