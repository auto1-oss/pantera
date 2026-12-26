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

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Trusted OpenPGP public keys kept per scope, with trust on first use.
 *
 * <p>A scope is a namespace of publishers: {@code maven} for the global
 * Maven keyring, {@code terraform:<registry host>/<namespace>} for a
 * Terraform registry namespace. The first key offered for a scope that has no
 * trusted key is pinned as trusted; a different key offered later is stored
 * as pending until an admin approves or drops it. A scope can also carry a
 * mark that says whether packages without a signature are allowed.</p>
 *
 * <p>Scope names are compared in lower case: every method puts its scope
 * through {@link #scope(String)}, so two spellings of one namespace are one
 * scope. A key is stored under the 64-bit id of its primary key; a lookup by
 * key id also finds the key by the id of a subkey, since publishers sign with
 * subkeys, but only of a subkey its primary key bound for signing and did not
 * revoke. A primary key that revoked itself gives no key at all
 * ({@link ArmoredKey#keys(String)}). Old rows, added by hand on 2.2.20 or
 * stored by a 2.3.0 pre-release, may hold several keys or sit under the id
 * of a subkey;
 * each trusts only its own key, and a row under a subkey's id only that
 * subkey ({@link ArmoredKey#keys(String, String)}).</p>
 *
 * <p>Implementations may read the database: call them from a worker thread,
 * never from an event loop. A store that cannot be read throws
 * {@link IllegalStateException}; it never answers as if a key were unknown.</p>
 *
 * @since 2.2.21
 */
public interface ScopedKeyring {

    /**
     * The longest scope name the store keeps ({@code VARCHAR(255)}).
     */
    int MAX_SCOPE = 255;

    /**
     * The scope of the keys Maven and Gradle repositories with
     * {@code verifyPgp} verify {@code .asc} signatures against. Only an admin
     * adds a key to it: nothing is pinned on first use.
     */
    String MAVEN = "maven";

    /**
     * What a scope says about a key.
     */
    enum Trust {
        /**
         * The key is trusted in the scope.
         */
        TRUSTED,

        /**
         * The key is stored and waits for an admin.
         */
        PENDING,

        /**
         * The scope does not hold the key.
         */
        UNKNOWN
    }

    /**
     * Whether a scope allows packages without a signature.
     */
    enum Mark {
        /**
         * No mark: a signature is expected.
         */
        NONE,

        /**
         * An unsigned package was asked for; an admin has not decided.
         */
        UNSIGNED_WAITING,

        /**
         * An admin allows unsigned packages in the scope.
         */
        UNSIGNED_ALLOWED
    }

    /**
     * A change refused because it would let a revoked key verify
     * ({@link #add}, {@link #drop}): a change never un-revokes
     * ({@link ScopeSnapshot#keepRevoked}). The scope is left as it was. The
     * refusal names the revoked keys and the rows to drop first, in order:
     * rows that hold those keys, so dropping them takes trust away; with
     * them gone, the change is no longer refused for those keys.
     */
    final class Widening extends IllegalStateException {

        /**
         * Id of the key the change adds or drops.
         */
        private final String key;

        /**
         * Ids of the revoked keys that would verify.
         */
        private final List<String> keys;

        /**
         * Ids of the rows to drop first, in order.
         */
        private final List<String> rows;

        /**
         * Ctor.
         *
         * @param scope Scope, in lower case
         * @param key Id of the key the change adds or drops
         * @param keys Ids of the revoked keys that would verify
         * @param rows Ids of the rows to drop first, in order
         */
        public Widening(
            final String scope, final String key, final List<String> keys, final List<String> rows
        ) {
            super(
                "Changing PGP key " + key + " in scope " + scope + " would let keys verify that"
                    + " are revoked now: " + String.join(", ", keys) + "; drop their rows first,"
                    + " in this order: " + String.join(", ", rows)
            );
            this.key = key;
            this.keys = List.copyOf(keys);
            this.rows = List.copyOf(rows);
        }

        /**
         * Id of the key the change adds or drops.
         *
         * @return 16 upper-case hex digits
         */
        public String key() {
            return this.key;
        }

        /**
         * Ids of the revoked keys that would verify: their primary keys.
         *
         * @return Ids, 16 upper-case hex digits, in order
         */
        public List<String> keys() {
            return this.keys;
        }

        /**
         * Ids of the rows to drop first, in the order that lets each drop
         * go through: rows that hold the revoked keys.
         *
         * @return Ids, as stored
         */
        public List<String> rows() {
            return this.rows;
        }
    }

    /**
     * What a drop did ({@link #drop}).
     *
     * @param removed Ids of the rows removed, as stored, in order
     * @param lastTrusted Whether nothing was removed because the rows the
     *  drop would remove hold every trusted key of the scope
     */
    record Dropped(List<String> removed, boolean lastTrusted) {

        /**
         * Ctor.
         * @param removed Ids of the rows removed, as stored, in order
         * @param lastTrusted Whether nothing was removed because the rows
         *  the drop would remove hold every trusted key of the scope
         */
        public Dropped {
            removed = List.copyOf(removed);
        }

        /**
         * A drop that removed rows.
         * @param removed Ids of the rows removed, as stored, in order
         * @return Drop
         */
        public static Dropped rows(final List<String> removed) {
            return new Dropped(removed, false);
        }

        /**
         * A drop that found no such key.
         * @return Drop
         */
        public static Dropped none() {
            return new Dropped(List.of(), false);
        }

        /**
         * A drop refused because it would remove the last trusted key.
         * @return Drop
         */
        public static Dropped refused() {
            return new Dropped(List.of(), true);
        }
    }

    /**
     * A stored key.
     *
     * @param scope Scope, in lower case
     * @param keyIdHex 64-bit id of the primary key, 16 upper-case hex digits
     * @param fingerprint Fingerprint of the primary key, 40 upper-case hex digits
     * @param armored ASCII-armored public key
     * @param state {@code trusted} or {@code pending}
     * @param requestedFor What asked for the key on first use, or null
     * @param uploadedBy Who stored the key: an admin, or {@code first-use}
     * @param uploadedAt When the key was stored
     * @param description What an admin wrote about the key, or null
     */
    record ScopedKey(String scope, String keyIdHex, String fingerprint, String armored, String state,
                     String requestedFor, String uploadedBy, Instant uploadedAt,
                     String description) { }

    /**
     * The mark of a scope.
     *
     * @param scope Scope, in lower case
     * @param mark Mark, never {@link Mark#NONE}
     * @param requestedFor What asked for an unsigned package, or null
     * @param markedBy Admin who set the mark, or null while it waits
     * @param markedAt When the mark was set
     */
    record ScopeMark(String scope, Mark mark, String requestedFor, String markedBy,
                     Instant markedAt) { }

    /**
     * The trusted keys of a scope, as a {@link KeyringStore} for
     * {@link PgpVerifier}. The view reads the keyring on every lookup, so it
     * follows changes of the scope.
     *
     * @param scope Scope
     * @return Trusted keys of the scope, by the id of a key or subkey
     */
    KeyringStore trusted(String scope);

    /**
     * The trusted keys of a scope.
     *
     * @param scope Scope
     * @return Trusted keys, ordered by key id
     */
    List<ScopedKey> trustedKeys(String scope);

    /**
     * What a scope says about a key.
     *
     * @param scope Scope
     * @param keyId 64-bit id of the key or of one of its subkeys
     * @return Trust of the key in the scope
     */
    Trust trust(String scope, long keyId);

    /**
     * Pins armored as trusted when the scope has no trusted key, else stores it pending. Returns the resulting state.
     *
     * <p>Only what the key's primary key verifiably signed is stored
     * ({@link ArmoredKey#parse(byte[])}). A key that verifies nothing
     * ({@link ScopeSnapshot#usable(ArmoredKey, List)}: its primary key is
     * revoked, by itself or by a designated revoker whose key the scope
     * holds, or has no valid user id, or neither the primary key nor a
     * subkey may sign data) is never pinned: it is stored pending, even in a scope without a
     * trusted key, and the offer is logged ({@code pgp_key_unusable}).</p>
     *
     * <p>A key the scope already holds keeps its state and takes what this
     * copy adds to the stored one ({@link ArmoredKey#refreshes(String)}): a
     * later expiry, a new subkey or a revocation its primary key signed. A
     * copy that adds nothing changes nothing; one that would make the stored
     * key larger than {@value ArmoredKey#MAX_BYTES} bytes is not joined and
     * is logged ({@code pgp_key_too_large}).</p>
     *
     * <p>The key is stored as uploaded by {@code first-use}. A different key
     * under the id of a stored one (a 64-bit id collision) is not stored and
     * is {@link Trust#PENDING}: only the stored key is ever trusted under its
     * id.</p>
     *
     * @param scope Scope
     * @param armored One OpenPGP public key, ASCII-armored or binary
     * @param requestedFor What asked for the key, for the admin
     * @return {@link Trust#TRUSTED} or {@link Trust#PENDING}
     * @throws IllegalArgumentException When armored is not one public key of
     *  at most {@value ArmoredKey#MAX_BYTES} bytes
     */
    Trust offer(String scope, byte[] armored, String requestedFor);

    /**
     * The mark of a scope.
     *
     * @param scope Scope
     * @return Mark, {@link Mark#NONE} when the scope has none
     */
    Mark mark(String scope);

    /**
     * Note that an unsigned package was asked for in a scope: marks the scope
     * {@link Mark#UNSIGNED_WAITING} unless it already has a mark.
     *
     * @param scope Scope
     * @param requestedFor What asked for the package, for the admin
     */
    void unsignedWaiting(String scope, String requestedFor);

    /**
     * Every stored key, of every scope and state.
     *
     * @return Keys, ordered by scope and key id
     */
    List<ScopedKey> all();

    /**
     * Every scope that has a mark.
     *
     * @return Marks, ordered by scope
     */
    List<ScopeMark> marks();

    /**
     * Store a key as trusted, whatever else the scope holds. A key the scope
     * already holds becomes trusted and takes the new data; when the stored
     * copy is the same key, the two copies are joined, so a revocation the
     * stored copy carries is kept ({@link ArmoredKey#over(String)}), and a
     * revocation the new copy carries is taken. A joined key that verifies
     * nothing keeps the state of its row ({@link ScopeSnapshot#added}): a
     * pending key is not trusted that way; and the old rows under its
     * subkeys' ids are dropped in the same change
     * ({@link ScopeSnapshot#retired}), so none keeps trusting a subkey of
     * it. A joined key that may sign drops in the same way the old rows
     * under the ids of the subkeys it revoked. An old row is the key's only
     * when its block holds the key (same fingerprint). The add never
     * un-revokes ({@link ScopeSnapshot#keepRevoked}): when the join or the
     * drop would let a key verify that is revoked in the scope or by this
     * copy, nothing is changed. Only what the key's primary key verifiably
     * signed is stored.
     *
     * @param scope Scope
     * @param armored One OpenPGP public key, ASCII-armored or binary
     * @param description Description for the admin, or null
     * @param actor Admin who adds the key
     * @throws IllegalArgumentException When armored is not one public key of
     *  at most {@value ArmoredKey#MAX_BYTES} bytes, or joined with the stored
     *  copy it takes more
     * @throws Widening When the add would let a revoked key verify; the
     *  scope is left as it was
     */
    void add(String scope, byte[] armored, String description, String actor);

    /**
     * Trust a pending key.
     *
     * @param scope Scope
     * @param keyIdHex Id of the primary key, 16 hex digits
     * @param actor Admin who approves
     * @return Whether the scope held the key as pending
     */
    boolean approve(String scope, String keyIdHex, String actor);

    /**
     * Remove a key from a scope, trusted or pending, with the old rows (added
     * by hand on 2.2.20 or stored by a 2.3.0 pre-release) that share a key or
     * subkey with it ({@link ScopeSnapshot#dropped}). The rows to remove, and whether they
     * hold the last trusted keys of the scope, are read under the lock of the
     * scope that the removal holds, so two drops at the same moment cannot
     * both pass the check. The drop never un-revokes
     * ({@link ScopeSnapshot#keepRevoked}): when it would let a key verify
     * that is revoked in the scope, as dropping the only copy the scope
     * holds of a designated revoker's key would, nothing is removed.
     *
     * @param scope Scope
     * @param keyIdHex Id of the key, 16 hex digits
     * @param keepTrusted Whether to remove nothing when the drop would leave
     *  the scope without the trusted keys it holds
     *  ({@link ScopeSnapshot#lastTrusted})
     * @param actor Admin who drops the key
     * @return The rows removed: none when the scope does not hold the key or
     *  keepTrusted refused the drop
     * @throws Widening When the drop would let a revoked key verify; the
     *  scope is left as it was
     */
    Dropped drop(String scope, String keyIdHex, boolean keepTrusted, String actor);

    /**
     * Set the mark of a scope; {@link Mark#NONE} removes it.
     *
     * @param scope Scope
     * @param mark Mark
     * @param actor Admin who sets the mark
     */
    void setMark(String scope, Mark mark, String actor);

    /**
     * Forget every cached lookup, so the next one reads the store.
     */
    void invalidate();

    /**
     * The name of a scope as the keyring keeps it: in lower case, since
     * registry namespaces are case-insensitive and two spellings of one
     * namespace must never be two scopes.
     *
     * @param scope Scope as given
     * @return Scope in lower case
     * @throws IllegalArgumentException When the scope is blank or too long
     */
    static String scope(final String scope) {
        Objects.requireNonNull(scope, "scope");
        if (scope.isBlank() || scope.length() > ScopedKeyring.MAX_SCOPE) {
            throw new IllegalArgumentException(
                "A key scope is 1 to " + ScopedKeyring.MAX_SCOPE + " characters: " + scope
            );
        }
        return scope.toLowerCase(Locale.ROOT);
    }

    /**
     * A primary key id as the keyring keeps it.
     *
     * @param keyIdHex Key id as given
     * @return Key id in upper case
     */
    static String keyIdHex(final String keyIdHex) {
        return Objects.requireNonNull(keyIdHex, "keyIdHex").toUpperCase(Locale.ROOT);
    }
}
