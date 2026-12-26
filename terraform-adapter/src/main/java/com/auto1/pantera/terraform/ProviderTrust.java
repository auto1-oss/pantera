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
package com.auto1.pantera.terraform;

import com.auto1.pantera.audit.AuditEvent;
import com.auto1.pantera.audit.AuditServiceRegistry;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.security.pgp.ArmoredKey;
import com.auto1.pantera.security.pgp.PgpVerifier;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.bouncycastle.openpgp.PGPCompressedData;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPObjectFactory;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;

/**
 * Whether a provider's {@code SHA256SUMS} is signed by a key we trust.
 *
 * <p>The keys that count are those of the scope ({@link ScopedKeyring}),
 * never the ones the registry names: a registry that was taken over offers
 * whatever key it likes. A registry's key is only ever offered to the scope,
 * and only when it holds the key that made the signature and our keys do not
 * verify it; the scope pins it on first use, refreshes a pin it already holds
 * (a later expiry, a new subkey) or stores it pending for an admin
 * ({@link ScopedKeyring#offer}). The signature is then checked once more
 * against the scope. A signature our keys verify offers nothing, so a
 * request writes nothing.</p>
 *
 * <p>A package without a signature, or with one while the registry names no
 * key and the scope trusts none, is unsigned: allowed only in a scope an
 * admin marked {@link ScopedKeyring.Mark#UNSIGNED_ALLOWED}; otherwise the
 * scope is marked as waiting for that decision.</p>
 *
 * <p>A Troubleshoot replay checks through {@link #replay()}: the same
 * verdicts, but the keyring is only read, and nothing is logged or audited
 * as pinned or pending.</p>
 *
 * <p>The keyring may read a database: call this from a worker thread. A
 * keyring that cannot be read throws {@link IllegalStateException}, which
 * this class lets through: an outage of the keyring is never an untrusted
 * key.</p>
 *
 * @since 2.2.21
 */
public final class ProviderTrust {

    /**
     * Reason: the signature is not made by a key the scope trusts.
     */
    public static final String UNTRUSTED = "untrusted_key";

    /**
     * Reason: no signature, and the scope does not allow that.
     */
    public static final String UNSIGNED = "unsigned";

    /**
     * Reason: a trusted key's signature does not match the file.
     */
    public static final String TAMPERED = "tampered";

    /**
     * Reason: the signature cannot be read.
     */
    public static final String MALFORMED = "malformed";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Actor of the audit events: nobody asked, the system decided.
     */
    private static final String SYSTEM = "system";

    /**
     * Most keys of a registry answer looked at: each one is parsed and its
     * self-signatures verified.
     */
    private static final int MAX_OFFERED = 16;

    /**
     * Keys by scope.
     */
    private final ScopedKeyring keyring;

    /**
     * Whether this check answers a Troubleshoot replay: it changes nothing
     * and reports nothing.
     */
    private final boolean replay;

    /**
     * Ctor.
     *
     * @param keyring Keys by scope
     */
    public ProviderTrust(final ScopedKeyring keyring) {
        this(keyring, false);
    }

    /**
     * Ctor.
     *
     * @param keyring Keys by scope
     * @param replay Whether the check answers a replay
     */
    private ProviderTrust(final ScopedKeyring keyring, final boolean replay) {
        this.keyring = keyring;
        this.replay = replay;
    }

    /**
     * Verifies SHA256SUMS against the scope's trusted keys; pins or marks
     * pending per {@link ScopedKeyring#offer}.
     *
     * @param scope Key scope, {@code terraform:<registry host>/<namespace>}
     * @param shasums The {@code SHA256SUMS} file
     * @param signature Its detached signature, when there is one
     * @param offered Keys the registry names
     * @param requestedFor What asked, for an admin who looks at the scope
     * @return Verdict
     * @throws IllegalStateException When the keyring cannot be read
     */
    public Verdict verify(
        final String scope, final byte[] shasums, final Optional<byte[]> signature,
        final List<SigningKey> offered, final String requestedFor
    ) {
        final String name = ScopedKeyring.scope(scope);
        final Verdict res;
        if (signature.isEmpty() || signature.get().length == 0) {
            res = this.unsigned(name, requestedFor);
        } else {
            final OptionalLong signer = ProviderTrust.signer(signature.get());
            if (signer.isEmpty()) {
                res = new Refused(ProviderTrust.MALFORMED);
            } else {
                res = this.signed(
                    name, shasums, signature.get(), signer.getAsLong(), offered, requestedFor
                );
            }
        }
        return res;
    }

    /**
     * The same check for a Troubleshoot replay, which must leave the keyring
     * as it found it: over a {@link ReplayKeyring}, an offer pins no key and
     * stores no pending one, a scope is not marked, and nothing is logged or
     * audited as pinned or pending. A refusal says in its note what a
     * client's request would have done instead (a first-use pin, a pending
     * key).
     *
     * @return Check for a replay
     */
    public ProviderTrust replay() {
        return new ProviderTrust(new ReplayKeyring(this.keyring), true);
    }

    /**
     * A check that never writes the keyring, for files whose keys an admin
     * pre-seeds (HashiCorp's releases): the keyring is only read, as for a
     * Troubleshoot replay ({@link #replay()}); no key is offered, pinned or
     * stored pending, no scope is marked, and nothing is logged or audited as
     * pinned or pending.
     *
     * @return Read-only check
     */
    ProviderTrust readOnly() {
        return this.replay();
    }

    /**
     * The keys a client may check the signature with: the trusted keys of
     * the scope that may still verify (a revoked one is left out), armored
     * as stored.
     *
     * @param scope Key scope
     * @return Keys, ordered by key id
     * @throws IllegalStateException When the keyring cannot be read
     */
    public List<ScopedKeyring.ScopedKey> signers(final String scope) {
        return this.keyring.trustedKeys(ScopedKeyring.scope(scope)).stream()
            .filter(ProviderTrust::usable)
            .toList();
    }

    /**
     * Verdict on a signed file.
     *
     * @param scope Scope, in lower case
     * @param shasums Signed file
     * @param signature Signature
     * @param signer Id of the key that made it
     * @param offered Keys the registry names
     * @param requestedFor What asked
     * @return Verdict
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private Verdict signed(
        final String scope, final byte[] shasums, final byte[] signature, final long signer,
        final List<SigningKey> offered, final String requestedFor
    ) {
        final PgpVerifier verifier = new PgpVerifier(this.keyring.trusted(scope));
        final PgpVerifier.Result first = verifier.verify(shasums, signature);
        final Verdict res;
        if (first == PgpVerifier.Result.UNTRUSTED_KEY) {
            final Optional<ArmoredKey> match = this.match(scope, offered, signer);
            if (match.isPresent()) {
                final Offered offer = this.offer(scope, match.get(), signer, requestedFor);
                final Verdict again;
                if (offer.trusted()) {
                    again = ProviderTrust.verdict(verifier.verify(shasums, signature), signer);
                } else {
                    again = new Refused(ProviderTrust.UNTRUSTED);
                }
                if (again instanceof Refused refused && !offer.note().isEmpty()) {
                    res = new Refused(refused.reason(), offer.note());
                } else {
                    res = again;
                }
            } else if (offered.isEmpty() && this.keyring.trustedKeys(scope).isEmpty()) {
                // The registry names no key for the namespace (OpenTofu does
                // so for a provider whose keys it does not know) and nobody
                // trusts one: there is no signature anyone can check.
                res = this.unsigned(scope, requestedFor);
            } else {
                res = new Refused(ProviderTrust.UNTRUSTED);
            }
        } else {
            res = ProviderTrust.verdict(first, signer);
        }
        return res;
    }

    /**
     * Offer a registry's key to the scope, and report what came of it.
     *
     * @param scope Scope, in lower case
     * @param key The registry's key that holds the signing key
     * @param signer Id of the key that made the signature
     * @param requestedFor What asked
     * @return Whether the scope trusts the key now; for a replay, what a
     *  client's request would have done
     */
    private Offered offer(
        final String scope, final ArmoredKey key, final long signer, final String requestedFor
    ) {
        final boolean held = this.holds(scope, key);
        final boolean waiting = this.keyring.trust(scope, signer) == ScopedKeyring.Trust.PENDING;
        ScopedKeyring.Trust trust;
        try {
            trust = this.keyring.offer(
                scope, key.armored().getBytes(StandardCharsets.US_ASCII), requestedFor
            );
        } catch (final IllegalArgumentException err) {
            EcsLogger.warn(ProviderTrust.LOGGER)
                .message(
                    "The registry's PGP key could not be offered to scope " + scope
                        + ": key " + key.keyIdHex()
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_offer")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
            trust = ScopedKeyring.Trust.UNKNOWN;
        }
        String note = "";
        if (this.replay) {
            if (trust == ScopedKeyring.Trust.TRUSTED && !held) {
                note = ProviderTrust.replayed("would pin the registry's key on first use");
            } else if (trust == ScopedKeyring.Trust.TRUSTED) {
                note = ProviderTrust.replayed(
                    "would refresh the pinned key from the registry's copy"
                );
            } else if (trust == ScopedKeyring.Trust.PENDING && !waiting) {
                note = ProviderTrust.replayed(
                    "would store the registry's key as pending for an administrator"
                );
            }
        } else if (trust == ScopedKeyring.Trust.TRUSTED && !held) {
            ProviderTrust.report(scope, key, requestedFor, true);
        } else if (trust == ScopedKeyring.Trust.PENDING && !waiting) {
            ProviderTrust.report(scope, key, requestedFor, false);
        }
        return new Offered(trust == ScopedKeyring.Trust.TRUSTED, note);
    }

    /**
     * Verdict on a file without a signature anyone can check.
     *
     * @param scope Scope, in lower case
     * @param requestedFor What asked
     * @return {@link Unsigned} when the scope allows it, else refused
     */
    private Verdict unsigned(final String scope, final String requestedFor) {
        final ScopedKeyring.Mark mark = this.keyring.mark(scope);
        final Verdict res;
        if (mark == ScopedKeyring.Mark.UNSIGNED_ALLOWED) {
            res = new Unsigned();
        } else if (mark == ScopedKeyring.Mark.NONE && this.replay) {
            res = new Refused(
                ProviderTrust.UNSIGNED,
                ProviderTrust.replayed(
                    "would mark the namespace as waiting for an administrator"
                )
            );
        } else {
            if (mark == ScopedKeyring.Mark.NONE) {
                this.keyring.unsignedWaiting(scope, requestedFor);
                EcsLogger.warn(ProviderTrust.LOGGER)
                    .message(
                        "An unsigned provider was asked for in scope " + scope
                            + "; the scope waits for an admin to allow unsigned packages or"
                            + " not: requested for " + requestedFor
                    )
                    .eventCategory("configuration")
                    .eventAction("pgp_scope_unsigned_waiting")
                    .eventOutcome("failure")
                    .field("event.reason", ProviderTrust.UNSIGNED)
                    .field("log.source", "application")
                    .log();
            }
            res = new Refused(ProviderTrust.UNSIGNED);
        }
        return res;
    }

    /**
     * Note of a replay's refusal: what a client's request would have done,
     * and that the replay changed nothing.
     *
     * @param would What a client's request would have done
     * @return Note
     */
    private static String replayed(final String would) {
        return "a client's request " + would + "; this replay changed nothing";
    }

    /**
     * Log and audit a key the scope pinned or stored pending.
     *
     * @param scope Scope
     * @param key The key
     * @param requestedFor What asked
     * @param pinned True when pinned, false when pending
     */
    private static void report(
        final String scope, final ArmoredKey key, final String requestedFor,
        final boolean pinned
    ) {
        final String what = "scope " + scope + ", key " + key.keyIdHex() + ", fingerprint "
            + key.fingerprint() + ", requested for " + requestedFor;
        if (pinned) {
            EcsLogger.info(ProviderTrust.LOGGER)
                .message("A PGP key was pinned on first use: " + what)
                .eventCategory("configuration")
                .eventAction("pgp_key_pinned")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else {
            EcsLogger.warn(ProviderTrust.LOGGER)
                .message(
                    "A PGP key the scope does not trust signed a provider; it waits for an"
                        + " admin: " + what
                )
                .eventCategory("configuration")
                .eventAction("pgp_key_pending")
                .eventOutcome("failure")
                .field("event.reason", ProviderTrust.UNTRUSTED)
                .field("log.source", "application")
                .log();
        }
        AuditServiceRegistry.instance().sharedService().record(
            new AuditEvent(
                Instant.now(), ProviderTrust.SYSTEM,
                pinned ? "PGP_KEY_PINNED" : "PGP_KEY_PENDING", scope,
                Map.of(
                    "key_id_hex", key.keyIdHex(),
                    "fingerprint", key.fingerprint(),
                    "requested_for", String.valueOf(requestedFor)
                ),
                true, null
            )
        );
    }

    /**
     * The registry's key that holds a key fit to have made a signature; or
     * a copy of a key the scope trusts that holds the signature's key,
     * though it may not sign: offered, it is joined with the stored copy,
     * so a revocation it carries reaches the stored key. Keys that cannot
     * be read are skipped; only the first {@value #MAX_OFFERED} are looked
     * at.
     *
     * @param scope Scope, in lower case
     * @param offered Keys the registry names
     * @param signer Id of the key that made the signature
     * @return The key, as kept from what its primary key signed
     */
    private Optional<ArmoredKey> match(
        final String scope, final List<SigningKey> offered, final long signer
    ) {
        Optional<ArmoredKey> res = Optional.empty();
        for (final SigningKey key : offered.subList(
            0, Math.min(offered.size(), ProviderTrust.MAX_OFFERED)
        )) {
            try {
                final ArmoredKey parsed = ArmoredKey.parse(
                    key.asciiArmor().getBytes(StandardCharsets.UTF_8)
                );
                if (ArmoredKey.keys(parsed.armored()).containsKey(signer)
                    || (ArmoredKey.ids(parsed.armored(), parsed.keyIdHex())
                        .contains(ArmoredKey.hex(signer)) && this.holds(scope, parsed))) {
                    res = Optional.of(parsed);
                    break;
                }
            } catch (final IllegalArgumentException | UncheckedIOException err) {
                EcsLogger.debug(ProviderTrust.LOGGER)
                    .message("A PGP key the registry names cannot be read: " + key.keyId())
                    .eventCategory("configuration")
                    .eventAction("pgp_key_offer")
                    .eventOutcome("failure")
                    .error(err)
                    .field("log.source", "application")
                    .log();
            }
        }
        return res;
    }

    /**
     * Whether the scope trusts a key: a trusted row holds its fingerprint.
     *
     * @param scope Scope, in lower case
     * @param key The key
     * @return Whether it does
     */
    private boolean holds(final String scope, final ArmoredKey key) {
        return this.keyring.trustedKeys(scope).stream()
            .anyMatch(row -> row.fingerprint().equalsIgnoreCase(key.fingerprint()));
    }

    /**
     * Verdict of a check.
     *
     * @param result What the verifier said
     * @param signer Id of the key that made the signature
     * @return Verdict
     */
    private static Verdict verdict(final PgpVerifier.Result result, final long signer) {
        return switch (result) {
            case VERIFIED -> new Verified(ArmoredKey.hex(signer));
            case TAMPERED -> new Refused(ProviderTrust.TAMPERED);
            case MALFORMED, MISSING_SIGNATURE -> new Refused(ProviderTrust.MALFORMED);
            case UNTRUSTED_KEY -> new Refused(ProviderTrust.UNTRUSTED);
        };
    }

    /**
     * Whether a stored key may verify anything.
     *
     * @param key Stored key
     * @return False for a revoked key or one that cannot be read
     */
    private static boolean usable(final ScopedKeyring.ScopedKey key) {
        boolean res;
        try {
            res = ArmoredKey.usable(key.armored());
        } catch (final IllegalArgumentException err) {
            res = false;
        }
        return res;
    }

    /**
     * Id of the key that made a detached signature, read as
     * {@link PgpVerifier} reads it: the first signature of the block.
     *
     * @param signature ASCII-armored or binary signature
     * @return Key id; empty when no signature can be read
     */
    private static OptionalLong signer(final byte[] signature) {
        OptionalLong res = OptionalLong.empty();
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(signature)
        )) {
            final PGPObjectFactory factory = new BcPGPObjectFactory(decoder);
            Object obj = factory.nextObject();
            if (obj instanceof PGPCompressedData compressed) {
                obj = new BcPGPObjectFactory(compressed.getDataStream()).nextObject();
            }
            for (int depth = 0; obj != null && res.isEmpty() && depth < 5; depth = depth + 1) {
                if (obj instanceof PGPSignatureList list && !list.isEmpty()) {
                    res = OptionalLong.of(list.get(0).getKeyID());
                } else if (obj instanceof PGPSignature single) {
                    res = OptionalLong.of(single.getKeyID());
                } else {
                    obj = factory.nextObject();
                }
            }
        } catch (final IOException | PGPException | RuntimeException err) {
            res = OptionalLong.empty();
        }
        return res;
    }

    /**
     * What an offer came to.
     *
     * @param trusted Whether the scope trusts the key now
     * @param note For a replay, what a client's request would have done;
     *  empty otherwise
     */
    private record Offered(boolean trusted, String note) {
    }

    /**
     * What a check of a {@code SHA256SUMS} came to.
     *
     * @since 2.2.21
     */
    public sealed interface Verdict permits Verified, Unsigned, Refused {
    }

    /**
     * Signed by a key the scope trusts.
     *
     * @param keyIdHex Id of the key that made the signature, 16 upper-case
     *  hex digits
     * @since 2.2.21
     */
    public record Verified(String keyIdHex) implements Verdict {
    }

    /**
     * Not signed, and the scope is marked {@code unsigned_allowed}.
     *
     * @since 2.2.21
     */
    public record Unsigned() implements Verdict {
    }

    /**
     * Refused.
     *
     * @param reason {@code untrusted_key}, {@code unsigned}, {@code tampered}
     *  or {@code malformed}
     * @param note For a replay, what a client's request would have done and
     *  that the replay changed nothing; empty otherwise
     * @since 2.2.21
     */
    public record Refused(String reason, String note) implements Verdict {

        /**
         * Ctor.
         *
         * @param reason Reason
         */
        public Refused(final String reason) {
            this(reason, "");
        }
    }
}
