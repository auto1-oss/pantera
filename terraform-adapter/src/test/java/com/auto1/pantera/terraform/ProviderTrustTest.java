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
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ProviderTrust}.
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
final class ProviderTrustTest {

    /**
     * Scope of the tests, as a caller may spell it.
     */
    private static final String SCOPE = "terraform:registry.example.com/Example";

    /**
     * Scope as the keyring keeps it.
     */
    private static final String STORED = "terraform:registry.example.com/example";

    /**
     * What asked.
     */
    private static final String ASKED = "example/demo 1.0.0";

    /**
     * Signed file.
     */
    private static final byte[] SUMS = (
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
            + "  terraform-provider-demo_1.0.0_linux_amd64.zip\n"
    ).getBytes(StandardCharsets.US_ASCII);

    /**
     * When the expiring key was created.
     */
    private static final Instant CREATED = Instant.parse("2020-01-01T00:00:00Z");

    /**
     * A key whose primary key signs.
     */
    private static TestPgpKeys first;

    /**
     * Another key whose primary key signs.
     */
    private static TestPgpKeys second;

    /**
     * A key that signs with a subkey.
     */
    private static TestPgpKeys subkeyed;

    /**
     * A key whose primary key signs and expired a day after its creation.
     */
    private static TestPgpKeys ephemeral;

    /**
     * Audit events recorded.
     */
    private final List<AuditEvent> audits = new CopyOnWriteArrayList<>();

    /**
     * Keyring under the trust.
     */
    private WatchedKeyring keyring;

    @BeforeAll
    static void keys() {
        ProviderTrustTest.first = TestPgpKeys.generate("first@example.com");
        ProviderTrustTest.second = TestPgpKeys.generate("second@example.com");
        ProviderTrustTest.subkeyed = TestPgpKeys.withSigningSubkey("sub@example.com");
        ProviderTrustTest.ephemeral = TestPgpKeys.withExpiringPrimary(
            "ephemeral@example.com", ProviderTrustTest.CREATED, Duration.ofDays(1)
        );
    }

    @BeforeEach
    void setUp() {
        this.keyring = new WatchedKeyring();
        AuditServiceRegistry.instance().setSharedService(
            event -> {
                this.audits.add(event);
                return CompletableFuture.completedFuture(null);
            }
        );
    }

    @AfterEach
    void tearDown() {
        AuditServiceRegistry.instance().clear();
    }

    @Test
    void firstUsePinsAndVerifies() {
        final ProviderTrust.Verdict verdict = this.verify(
            first.sign(SUMS), List.of(ProviderTrustTest.offered(first))
        );
        MatcherAssert.assertThat(
            "verified by the pinned key",
            verdict, new IsEqual<>(new ProviderTrust.Verified(first.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the key is pinned in the scope in lower case",
            this.keyring.trust(STORED, first.keyId()), new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat("one audit event", this.audits.size(), new IsEqual<>(1));
        final AuditEvent event = this.audits.get(0);
        MatcherAssert.assertThat("pinned", event.action(), new IsEqual<>("PGP_KEY_PINNED"));
        MatcherAssert.assertThat("by the system", event.actor(), new IsEqual<>("system"));
        MatcherAssert.assertThat("the scope", event.target(), new IsEqual<>(STORED));
        MatcherAssert.assertThat(
            "names the key", event.details().get("key_id_hex"), new IsEqual<>(first.keyIdHex())
        );
    }

    @Test
    void subkeySignatureMatchesOfferedKey() {
        MatcherAssert.assertThat(
            "a signature by a subkey finds the offered key that holds it",
            this.verify(subkeyed.sign(SUMS), List.of(ProviderTrustTest.offered(subkeyed))),
            new IsInstanceOf(ProviderTrust.Verified.class)
        );
    }

    @Test
    void keyRotationStoredPendingAndRefused() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        final ProviderTrust.Verdict verdict = this.verify(
            second.sign(SUMS), List.of(ProviderTrustTest.offered(second))
        );
        MatcherAssert.assertThat(
            "a new key of a pinned scope is refused",
            verdict, new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "the new key waits for an admin",
            this.keyring.trust(STORED, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat("one audit event", this.audits.size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "pending", this.audits.get(0).action(), new IsEqual<>("PGP_KEY_PENDING")
        );
    }

    @Test
    void pendingKeyNeverVerifies() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        this.keyring.offer(SCOPE, second.armored(), ASKED);
        for (int idx = 0; idx < 2; idx = idx + 1) {
            MatcherAssert.assertThat(
                "a pending key verifies nothing, however often it is offered",
                this.verify(second.sign(SUMS), List.of(ProviderTrustTest.offered(second))),
                new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
            );
        }
        MatcherAssert.assertThat(
            "still pending",
            this.keyring.trust(STORED, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "a key that already waits is not reported again", this.audits.size(), new IsEqual<>(0)
        );
    }

    @Test
    void expiredPinRefreshedByReofferVerifies() {
        this.keyring.offer(SCOPE, ephemeral.armored(), ASKED);
        final byte[] late = ephemeral.sign(SUMS, CREATED.plus(Duration.ofDays(2)));
        MatcherAssert.assertThat(
            "a signature made after the pin expired is refused while nobody renews it",
            this.verify(late, List.of()),
            new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "the renewed copy the registry offers refreshes the pin and verifies",
            this.verify(
                late,
                List.of(ProviderTrustTest.offered(ephemeral.renewed(Duration.ofDays(10))))
            ),
            new IsEqual<>(new ProviderTrust.Verified(ephemeral.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "a refresh is no new pin", this.audits.size(), new IsEqual<>(0)
        );
    }

    /**
     * A copy of the pinned key that carries a revocation is offered when
     * the pinned copy does not verify the signature, though the copy may
     * not sign: the pin takes the revocation and verifies nothing from then
     * on.
     */
    @Test
    void revokedCopyOfPinnedKeyRevokesThePin() {
        this.keyring.offer(SCOPE, ephemeral.armored(), ASKED);
        final byte[] early = ephemeral.sign(SUMS, CREATED.plus(Duration.ofHours(1)));
        final byte[] late = ephemeral.sign(SUMS, CREATED.plus(Duration.ofDays(2)));
        MatcherAssert.assertThat(
            "the pin verifies a signature made while it was valid",
            this.verify(early, List.of()),
            new IsEqual<>(new ProviderTrust.Verified(ephemeral.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "a renewed copy that is revoked verifies nothing",
            this.verify(
                late,
                List.of(
                    ProviderTrustTest.offered(ephemeral.renewed(Duration.ofDays(10)).revoked())
                )
            ),
            new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "the pin took the revocation of the copy offered",
            this.verify(early, List.of()),
            new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "a refresh is no new pin", this.audits.size(), new IsEqual<>(0)
        );
    }

    @Test
    void verifiedWithoutOffer() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        final int before = this.keyring.offers();
        MatcherAssert.assertThat(
            "verified",
            this.verify(
                first.sign(SUMS),
                List.of(ProviderTrustTest.offered(second), ProviderTrustTest.offered(first))
            ),
            new IsInstanceOf(ProviderTrust.Verified.class)
        );
        MatcherAssert.assertThat(
            "a signature our key verifies offers nothing", this.keyring.offers(),
            new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the registry's other key is not stored",
            this.keyring.trust(STORED, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
    }

    @Test
    void offeredKeyThatDidNotSignIsNotOffered() {
        MatcherAssert.assertThat(
            "refused",
            this.verify(first.sign(SUMS), List.of(ProviderTrustTest.offered(second))),
            new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "a key that did not make the signature is never pinned",
            this.keyring.all().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void tamperedRefused() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        MatcherAssert.assertThat(
            this.verify(
                first.sign("something else".getBytes(StandardCharsets.US_ASCII)),
                List.of(ProviderTrustTest.offered(first))
            ),
            new IsEqual<>(new ProviderTrust.Refused("tampered"))
        );
    }

    @Test
    void malformedSignatureRefused() {
        MatcherAssert.assertThat(
            this.verify(
                "not a signature".getBytes(StandardCharsets.US_ASCII),
                List.of(ProviderTrustTest.offered(first))
            ),
            new IsEqual<>(new ProviderTrust.Refused("malformed"))
        );
    }

    @Test
    void unsignedRefusedThenAllowedAfterMark() {
        final ProviderTrust trust = new ProviderTrust(this.keyring);
        MatcherAssert.assertThat(
            "no signature is refused",
            trust.verify(SCOPE, SUMS, Optional.empty(), List.of(), ASKED),
            new IsEqual<>(new ProviderTrust.Refused("unsigned"))
        );
        MatcherAssert.assertThat(
            "the scope waits for an admin",
            this.keyring.mark(STORED), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
        this.keyring.setMark(STORED, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin");
        MatcherAssert.assertThat(
            "allowed after the mark",
            trust.verify(SCOPE, SUMS, Optional.empty(), List.of(), ASKED),
            new IsEqual<>(new ProviderTrust.Unsigned())
        );
    }

    @Test
    void signatureWithoutOfferedKeyInEmptyScopeIsUnsigned() {
        MatcherAssert.assertThat(
            "a registry that names no key gives no signature to check",
            this.verify(first.sign(SUMS), List.of()),
            new IsEqual<>(new ProviderTrust.Refused("unsigned"))
        );
        MatcherAssert.assertThat(
            "the scope waits for an admin",
            this.keyring.mark(STORED), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
    }

    @Test
    void signatureWithoutOfferedKeyInPinnedScopeIsUntrusted() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        MatcherAssert.assertThat(
            "a signature our key did not make is no missing signature",
            this.verify(second.sign(SUMS), List.of()),
            new IsEqual<>(new ProviderTrust.Refused("untrusted_key"))
        );
        MatcherAssert.assertThat(
            "the scope is not marked",
            this.keyring.mark(STORED), new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
    }

    @Test
    void keyringFailurePropagates() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        this.keyring.breakDown();
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> this.verify(first.sign(SUMS), List.of(ProviderTrustTest.offered(first)))
        );
    }

    @Test
    void signersAreTrustedUsableKeys() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        this.keyring.offer(SCOPE, second.armored(), ASKED);
        final List<ScopedKeyring.ScopedKey> signers =
            new ProviderTrust(this.keyring).signers(SCOPE);
        MatcherAssert.assertThat("only the trusted key", signers.size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "the pinned one", signers.get(0).keyIdHex(), new IsEqual<>(first.keyIdHex())
        );
        this.keyring.offer(SCOPE, first.revoked().armored(), ASKED);
        MatcherAssert.assertThat(
            "a trusted key its owner revoked is not handed out",
            new ProviderTrust(this.keyring).signers(SCOPE).isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void replayPinsNothing() {
        final ProviderTrust.Verdict verdict = new ProviderTrust(this.keyring).replay().verify(
            SCOPE, SUMS, Optional.of(first.sign(SUMS)), List.of(ProviderTrustTest.offered(first)),
            ASKED
        );
        MatcherAssert.assertThat(
            "refused, saying why",
            verdict,
            new IsEqual<>(
                new ProviderTrust.Refused(
                    "untrusted_key",
                    "a client's request would pin the registry's key on first use;"
                        + " this replay changed nothing"
                )
            )
        );
        MatcherAssert.assertThat("nothing offered", this.keyring.offers(), new IsEqual<>(0));
        MatcherAssert.assertThat("nothing stored", this.keyring.all().isEmpty(), new IsEqual<>(true));
        MatcherAssert.assertThat("nothing audited", this.audits.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void replayStoresNoPendingKey() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        final int before = this.keyring.offers();
        MatcherAssert.assertThat(
            "refused, saying what a client's request would do",
            new ProviderTrust(this.keyring).replay().verify(
                SCOPE, SUMS, Optional.of(second.sign(SUMS)),
                List.of(ProviderTrustTest.offered(second)), ASKED
            ),
            new IsEqual<>(
                new ProviderTrust.Refused(
                    "untrusted_key",
                    "a client's request would store the registry's key as pending for an"
                        + " administrator; this replay changed nothing"
                )
            )
        );
        MatcherAssert.assertThat("nothing offered", this.keyring.offers(), new IsEqual<>(before));
        MatcherAssert.assertThat(
            "the key is not stored",
            this.keyring.trust(STORED, second.keyId()), new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat("nothing audited", this.audits.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void replayMarksNothing() {
        MatcherAssert.assertThat(
            "refused",
            new ProviderTrust(this.keyring).replay()
                .verify(SCOPE, SUMS, Optional.empty(), List.of(), ASKED),
            new IsEqual<>(
                new ProviderTrust.Refused(
                    "unsigned",
                    "a client's request would mark the namespace as waiting for an"
                        + " administrator; this replay changed nothing"
                )
            )
        );
        MatcherAssert.assertThat(
            "the scope is not marked",
            this.keyring.mark(STORED), new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
    }

    @Test
    void replayVerifiesWithThePinnedKey() {
        this.keyring.offer(SCOPE, first.armored(), ASKED);
        MatcherAssert.assertThat(
            new ProviderTrust(this.keyring).replay().verify(
                SCOPE, SUMS, Optional.of(first.sign(SUMS)), List.of(), ASKED
            ),
            new IsEqual<>(new ProviderTrust.Verified(first.keyIdHex()))
        );
    }

    private ProviderTrust.Verdict verify(final byte[] signature, final List<SigningKey> offered) {
        return new ProviderTrust(this.keyring).verify(
            SCOPE, SUMS, Optional.of(signature), offered, ASKED
        );
    }

    private static SigningKey offered(final TestPgpKeys key) {
        return new SigningKey(
            key.keyIdHex(), new String(key.armored(), StandardCharsets.US_ASCII)
        );
    }
}
