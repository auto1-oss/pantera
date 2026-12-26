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
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.message.MapMessage;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.StringContains;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsIterableContaining;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What every {@link ScopedKeyring} does, whether it keeps the keys in memory
 * or in the database. Public, with public tests, so that the database
 * implementation in another module can run it.
 *
 * @since 2.2.21
 */
public abstract class ScopedKeyringContract {

    /**
     * Scope of most tests.
     */
    protected static final String SCOPE = "terraform:registry.example.com/example";

    /**
     * Who asked for a key in the tests.
     */
    protected static final String ASKED = "registry.example.com/example/thing 1.2.3";

    /**
     * Data the tests sign, like a provider's SHA256SUMS.
     */
    private static final byte[] DATA =
        "0123abcd  terraform-provider-thing_1.2.3_linux_amd64.zip\n"
            .getBytes(StandardCharsets.UTF_8);

    /**
     * The scope that V155 moved the rows of 2.2.20's Maven keyring into.
     */
    private static final String MAVEN = "maven";

    /**
     * Fingerprint of a stored row that names no key of the tests.
     */
    private static final String OTHER = "0123456789ABCDEF0123456789ABCDEF01234567";

    /**
     * A key whose primary key signs.
     */
    private static TestPgpKeys first;

    /**
     * Another key whose primary key signs.
     */
    private static TestPgpKeys second;

    /**
     * A key that signs with its subkey.
     */
    private static TestPgpKeys subkeyed;

    /**
     * A key that signs with a subkey its primary key revoked.
     */
    private static TestPgpKeys revoked;

    /**
     * A key that signs with a subkey another key bound.
     */
    private static TestPgpKeys unbound;

    /**
     * A key that signs with a subkey bound for encryption only.
     */
    private static TestPgpKeys encrypting;

    /**
     * A key with a signing subkey whose primary key is revoked.
     */
    private static TestPgpKeys withdrawn;

    /**
     * A key with no key that may sign.
     */
    private static TestPgpKeys signless;

    /**
     * When {@link #expiring} was created.
     */
    private static final Instant CREATED = Instant.parse("2020-01-01T00:00:00Z");

    /**
     * A key created at {@link #CREATED} whose signing subkey expires a day
     * later.
     */
    private static TestPgpKeys expiring;

    /**
     * A key created at {@link #CREATED} whose primary key signs and expires a
     * day later.
     */
    private static TestPgpKeys ephemeral;

    @BeforeAll
    static void keys() {
        ScopedKeyringContract.first = TestPgpKeys.generate("first@example.com");
        ScopedKeyringContract.second = TestPgpKeys.generate("second@example.com");
        ScopedKeyringContract.subkeyed = TestPgpKeys.withSigningSubkey("sub@example.com");
        ScopedKeyringContract.revoked =
            TestPgpKeys.withSubkey("revoked@example.com", TestPgpKeys.Subkey.REVOKED);
        ScopedKeyringContract.unbound =
            TestPgpKeys.withSubkey("unbound@example.com", TestPgpKeys.Subkey.UNBOUND);
        ScopedKeyringContract.encrypting =
            TestPgpKeys.withSubkey("encrypting@example.com", TestPgpKeys.Subkey.ENCRYPTION);
        ScopedKeyringContract.withdrawn = TestPgpKeys.withRevokedPrimary("withdrawn@example.com");
        ScopedKeyringContract.signless = TestPgpKeys.withoutSigningKey("signless@example.com");
        ScopedKeyringContract.expiring = TestPgpKeys.withExpiringSubkey(
            "expiring@example.com", ScopedKeyringContract.CREATED, Duration.ofDays(1)
        );
        ScopedKeyringContract.ephemeral = TestPgpKeys.withExpiringPrimary(
            "ephemeral@example.com", ScopedKeyringContract.CREATED, Duration.ofDays(1)
        );
    }

    /**
     * An empty keyring.
     *
     * @return Keyring under test
     */
    protected abstract ScopedKeyring keyring();

    /**
     * Put a stored key into the keyring as it is, without any check: the way
     * a keyring holds a key whose 64-bit id collides with another key's.
     *
     * @param keyring Keyring from {@link #keyring()}
     * @param key Stored key
     */
    protected abstract void store(ScopedKeyring keyring, ScopedKeyring.ScopedKey key);

    @Test
    public void firstOfferPins() {
        final ScopedKeyring keyring = this.keyring();
        MatcherAssert.assertThat(
            "the first key offered for a scope is pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "and trusted from then on",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    public void secondDifferentKeyPending() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "another key offered for a scope with a trusted key waits",
            keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "it is pending",
            keyring.trust(ScopedKeyringContract.SCOPE, second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and the pinned key stays trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    public void sameKeyAgainStaysTrusted() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "the pinned key offered again is trusted",
            keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), "another request"),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "and is stored once",
            ScopedKeyringContract.ids(keyring.trustedKeys(ScopedKeyringContract.SCOPE)),
            new IsEqual<>(List.of(first.keyIdHex()))
        );
    }

    @Test
    public void pendingKeyOfferedAgainStaysPending() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a pending key offered again is still pending",
            keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), "another request"),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and is stored once",
            keyring.all().size(),
            new IsEqual<>(2)
        );
    }

    @Test
    public void approveMakesTrusted() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a pending key is approved",
            keyring.approve(ScopedKeyringContract.SCOPE, second.keyIdHex(), "admin"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "a key that is no longer pending is not approved again",
            keyring.approve(ScopedKeyringContract.SCOPE, second.keyIdHex(), "admin"),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor is a key the scope does not hold",
            keyring.approve("terraform:registry.example.com/other", second.keyIdHex(), "admin"),
            new IsEqual<>(false)
        );
    }

    @Test
    public void dropRemoves() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a stored key is dropped",
            keyring.drop(ScopedKeyringContract.SCOPE, first.keyIdHex(), false, "admin")
                .removed(),
            new IsEqual<>(List.of(first.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "and unknown afterwards",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "the scope has no trusted key left",
            keyring.trustedKeys(ScopedKeyringContract.SCOPE),
            new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "a key that is not stored is not dropped",
            keyring.drop(ScopedKeyringContract.SCOPE, first.keyIdHex(), false, "admin")
                .removed(),
            new IsEqual<>(List.of())
        );
    }

    @Test
    public void trustedViewOnlyTrusted() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED);
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a signature of the trusted key verifies",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "a signature of the pending key is untrusted",
            verifier.verify(ScopedKeyringContract.DATA, second.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the view does not hand out the pending key",
            keyring.trusted(ScopedKeyringContract.SCOPE).findByKeyId(second.keyId()).isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the trusted keys of the scope are the pinned one",
            ScopedKeyringContract.ids(keyring.trustedKeys(ScopedKeyringContract.SCOPE)),
            new IsEqual<>(List.of(first.keyIdHex()))
        );
    }

    @Test
    public void markRoundTrip() {
        final ScopedKeyring keyring = this.keyring();
        MatcherAssert.assertThat(
            "a scope has no mark at first",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
        keyring.unsignedWaiting(ScopedKeyringContract.SCOPE, ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "an unsigned package marks its scope as waiting",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
        keyring.setMark(ScopedKeyringContract.SCOPE, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin");
        MatcherAssert.assertThat(
            "an admin allows unsigned packages",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        keyring.unsignedWaiting(ScopedKeyringContract.SCOPE, "another request");
        MatcherAssert.assertThat(
            "another unsigned package does not take the permission back",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        keyring.setMark(ScopedKeyringContract.SCOPE, ScopedKeyring.Mark.NONE, "admin");
        MatcherAssert.assertThat(
            "an admin removes the mark",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
    }

    @Test
    public void scopesIsolated() {
        final ScopedKeyring keyring = this.keyring();
        final String left = "terraform:registry.example.com/x";
        final String right = "terraform:registry.example.com/y";
        keyring.offer(left, first.armored(), ScopedKeyringContract.ASKED);
        keyring.unsignedWaiting(left, ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a key trusted in one scope is unknown in another",
            keyring.trust(right, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "the other scope has no mark",
            keyring.mark(right),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
        MatcherAssert.assertThat(
            "the other scope pins its own first key",
            keyring.offer(right, second.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "and the same key can be stored in both scopes",
            keyring.offer(right, first.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "while it stays trusted in its own",
            keyring.trust(left, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    public void scopeCaseInsensitive() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(
            "terraform:registry.example.com/HashiCorp", first.armored(), ScopedKeyringContract.ASKED
        );
        MatcherAssert.assertThat(
            "another spelling of the namespace is the same scope",
            keyring.offer(
                "terraform:registry.example.com/hashicorp", second.armored(),
                ScopedKeyringContract.ASKED
            ),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "the pinned key is trusted under any spelling",
            keyring.trust("TERRAFORM:Registry.Example.com/HASHICORP", first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "and the scope is stored in lower case",
            keyring.all().stream().map(ScopedKeyring.ScopedKey::scope).distinct()
                .collect(Collectors.toList()),
            new IsEqual<>(List.of("terraform:registry.example.com/hashicorp"))
        );
        MatcherAssert.assertThat(
            "a pending key is approved under another spelling",
            keyring.approve(
                "Terraform:Registry.Example.com/HashiCorp", second.keyIdHex(), "admin"
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and trusted under any spelling",
            keyring.trust("terraform:registry.example.com/hashicorp", second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "a key is dropped under another spelling",
            keyring.drop(
                "TERRAFORM:REGISTRY.EXAMPLE.COM/HASHICORP", first.keyIdHex(), false, "admin"
            ).removed(),
            new IsEqual<>(List.of(first.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "and is gone under any spelling",
            keyring.trust("terraform:registry.example.com/HashiCorp", first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        keyring.unsignedWaiting("terraform:registry.example.com/HASHICORP", ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "an unsigned package marks the scope under any spelling",
            keyring.mark("Terraform:registry.example.com/hashicorp"),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
        keyring.setMark(
            "terraform:Registry.example.com/hashiCorp", ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin"
        );
        MatcherAssert.assertThat(
            "an admin sets the mark under another spelling",
            keyring.mark("terraform:registry.example.com/hashicorp"),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        keyring.setMark("TERRAFORM:registry.example.com/HashiCorp", ScopedKeyring.Mark.NONE, "admin");
        MatcherAssert.assertThat(
            "and removes it under another spelling",
            keyring.mark("terraform:registry.example.com/hashicorp"),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
    }

    @Test
    public void revokedSubkeyNotTrusted() {
        ScopedKeyringContract.unfitSubkey(this.keyring(), revoked);
    }

    @Test
    public void unboundSubkeyNotTrusted() {
        ScopedKeyringContract.unfitSubkey(this.keyring(), unbound);
    }

    @Test
    public void encryptionOnlySubkeyNotTrusted() {
        ScopedKeyringContract.unfitSubkey(this.keyring(), encrypting);
    }

    @Test
    public void revokedPrimaryNotTrusted() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, withdrawn.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a revoked primary key is not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, withdrawn.keyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        MatcherAssert.assertThat(
            "nor is its signing subkey",
            keyring.trust(ScopedKeyringContract.SCOPE, withdrawn.signingKeyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        MatcherAssert.assertThat(
            "and a signature of the subkey is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, withdrawn.sign(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    /**
     * A subkey is valid only while its primary key is, as GnuPG has it
     * ({@code merge_selfsigs}): once the primary key expired, a signature of
     * its subkey is refused, whatever the subkey's own expiry says. A later
     * expiry its primary key signs brings the subkey back.
     */
    @Test
    public void expiredPrimaryEndsItsSubkeys() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys forever = TestPgpKeys.withSubkeyOutlivingPrimary(
            "outliving@example.com", ScopedKeyringContract.CREATED, Duration.ofDays(1),
            Duration.ZERO
        );
        final TestPgpKeys later = TestPgpKeys.withSubkeyOutlivingPrimary(
            "outliving-later@example.com", ScopedKeyringContract.CREATED, Duration.ofDays(1),
            Duration.ofDays(10)
        );
        keyring.add(ScopedKeyringContract.SCOPE, forever.armored(), null, "admin");
        keyring.add(ScopedKeyringContract.SCOPE, later.armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        final Instant expiry = ScopedKeyringContract.CREATED.plus(Duration.ofDays(1));
        MatcherAssert.assertThat(
            "a signature of the subkey made while the primary key was valid verifies",
            verifier.verify(
                ScopedKeyringContract.DATA,
                forever.sign(ScopedKeyringContract.DATA, ScopedKeyringContract.CREATED.plusSeconds(3600))
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "one made in the second the primary key expires verifies, as in GnuPG",
            verifier.verify(ScopedKeyringContract.DATA, forever.sign(ScopedKeyringContract.DATA, expiry)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "one made a second later, by a subkey that never expires, is refused",
            verifier.verify(
                ScopedKeyringContract.DATA,
                forever.sign(ScopedKeyringContract.DATA, expiry.plusSeconds(1))
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "and so is one of a subkey that expires later than its primary key",
            verifier.verify(
                ScopedKeyringContract.DATA,
                later.sign(ScopedKeyringContract.DATA, expiry.plus(Duration.ofDays(1)))
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        keyring.offer(
            ScopedKeyringContract.SCOPE, later.renewed(Duration.ofDays(30)).armored(),
            "a later request"
        );
        MatcherAssert.assertThat(
            "once the primary key's owner extends it, the subkey verifies up to its own expiry",
            verifier.verify(
                ScopedKeyringContract.DATA,
                later.sign(ScopedKeyringContract.DATA, expiry.plus(Duration.ofDays(1)))
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "and no further",
            verifier.verify(
                ScopedKeyringContract.DATA,
                later.sign(ScopedKeyringContract.DATA, ScopedKeyringContract.CREATED.plus(Duration.ofDays(11)))
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    /**
     * A key is expired once the time its expiry names has passed, compared
     * as GnuPG compares it ({@code has_expired = key_expire >= curtime ? 0 :
     * key_expire} in {@code getkey.c}): a signature made in the very second
     * a primary key or a subkey expires still verifies, one made a second
     * later does not.
     */
    @Test
    public void expiryBoundaryAsGnuPgComparesIt() {
        final ScopedKeyring keyring = this.keyring();
        keyring.add(ScopedKeyringContract.SCOPE, ephemeral.armored(), null, "admin");
        keyring.add(ScopedKeyringContract.SCOPE, expiring.armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        final Instant expiry = ScopedKeyringContract.CREATED.plus(Duration.ofDays(1));
        MatcherAssert.assertThat(
            "a primary key that signs, in the second it expires and the next one",
            List.of(
                verifier.verify(
                    ScopedKeyringContract.DATA, ephemeral.sign(ScopedKeyringContract.DATA, expiry)
                ),
                verifier.verify(
                    ScopedKeyringContract.DATA,
                    ephemeral.sign(ScopedKeyringContract.DATA, expiry.plusSeconds(1))
                )
            ),
            new IsEqual<>(List.of(PgpVerifier.Result.VERIFIED, PgpVerifier.Result.UNTRUSTED_KEY))
        );
        MatcherAssert.assertThat(
            "a signing subkey, in the second it expires and the next one",
            List.of(
                verifier.verify(
                    ScopedKeyringContract.DATA, expiring.sign(ScopedKeyringContract.DATA, expiry)
                ),
                verifier.verify(
                    ScopedKeyringContract.DATA,
                    expiring.sign(ScopedKeyringContract.DATA, expiry.plusSeconds(1))
                )
            ),
            new IsEqual<>(List.of(PgpVerifier.Result.VERIFIED, PgpVerifier.Result.UNTRUSTED_KEY))
        );
    }

    /**
     * A revocation of a user id by its primary key is kept when the key is
     * stored, as GnuPG keeps it. A key with another valid user id still
     * verifies.
     */
    @Test
    public void userIdRevocationIsKept() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.generate("kept@example.com").withUserId(
            "gone@example.com", KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER, true
        );
        MatcherAssert.assertThat(
            "a key with a valid user id is pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, key.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "the stored copy keeps the revocation of the other user id",
            ScopedKeyringContract.revokedUserIds(keyring.all().get(0).armored()),
            new IsEqual<>(List.of("gone@example.com"))
        );
        MatcherAssert.assertThat(
            "and the key verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    /**
     * A primary key without a valid user id (one it certified and did not
     * revoke since) is not valid for verification, nor are its subkeys: GnuPG
     * imports no key without a self-signed user id. Such a key is never
     * pinned, and verifies nothing even when an admin adds it.
     */
    @Test
    public void keyWithoutValidUserIdVerifiesNothing() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys orphan =
            TestPgpKeys.withSigningSubkey("orphan@example.com").withUserIdRevoked();
        final TestPgpKeys bare = TestPgpKeys.withoutUserId();
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "a key whose only user id is revoked is not pinned, nor is a key with none",
                List.of(
                    keyring.offer(
                        ScopedKeyringContract.SCOPE, orphan.armored(), ScopedKeyringContract.ASKED
                    ),
                    keyring.offer(
                        ScopedKeyringContract.SCOPE, bare.armored(), ScopedKeyringContract.ASKED
                    )
                ),
                new IsEqual<>(List.of(ScopedKeyring.Trust.PENDING, ScopedKeyring.Trust.PENDING))
            );
            MatcherAssert.assertThat(
                "each is logged as unusable",
                Collections.frequency(logs.actions(), "pgp_key_unusable"),
                new IsEqual<>(2)
            );
        }
        keyring.add(ScopedKeyringContract.SCOPE, orphan.armored(), null, "admin");
        keyring.add(ScopedKeyringContract.SCOPE, bare.armored(), null, "admin");
        MatcherAssert.assertThat(
            "added by an admin, neither primary key nor the subkey is trusted",
            List.of(
                keyring.trust(ScopedKeyringContract.SCOPE, orphan.keyId()),
                keyring.trust(ScopedKeyringContract.SCOPE, orphan.signingKeyId()),
                keyring.trust(ScopedKeyringContract.SCOPE, bare.keyId())
            ),
            new IsEqual<>(
                List.of(
                    ScopedKeyring.Trust.UNKNOWN, ScopedKeyring.Trust.UNKNOWN,
                    ScopedKeyring.Trust.UNKNOWN
                )
            )
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "and their signatures are refused",
            List.of(
                verifier.verify(ScopedKeyringContract.DATA, orphan.sign(ScopedKeyringContract.DATA)),
                verifier.verify(ScopedKeyringContract.DATA, bare.sign(ScopedKeyringContract.DATA))
            ),
            new IsEqual<>(
                List.of(PgpVerifier.Result.UNTRUSTED_KEY, PgpVerifier.Result.UNTRUSTED_KEY)
            )
        );
    }

    /**
     * The certification of a revoked user id no longer speaks for the key,
     * as in GnuPG: a newer one that lets the primary key sign does not once
     * the user id it certifies is revoked.
     */
    @Test
    public void revokedUserIdDoesNotLetThePrimaryKeySign() {
        final ScopedKeyring keyring = this.keyring();
        final String other = "terraform:registry.example.com/other";
        final TestPgpKeys key = TestPgpKeys.withSigningSubkey("certifier@example.com");
        final TestPgpKeys granted = key.withUserId(
            "signer@example.com", KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER, false
        );
        final TestPgpKeys withdrawn = key.withUserId(
            "signer@example.com", KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER, true
        );
        keyring.add(ScopedKeyringContract.SCOPE, granted.armored(), null, "admin");
        keyring.add(other, withdrawn.armored(), null, "admin");
        MatcherAssert.assertThat(
            "the primary key signs while that user id stands",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, granted.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "and not once it is revoked",
            new PgpVerifier(keyring.trusted(other)).verify(
                ScopedKeyringContract.DATA, withdrawn.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "its subkey still verifies: the key has a valid user id",
            new PgpVerifier(keyring.trusted(other)).verify(
                ScopedKeyringContract.DATA, withdrawn.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    /**
     * A key stored before user id revocations were kept lost them: it stays
     * as stored, and takes the revocation when it is offered or added again.
     */
    @Test
    public void storedKeyTakesItsUserIdRevocationWhenOfferedAgain() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.withSigningSubkey("later@example.com");
        this.store(keyring, ScopedKeyringContract.trustedRow(key));
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "the stored copy verifies",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        keyring.offer(
            ScopedKeyringContract.SCOPE, key.withUserIdRevoked().armored(), "a later request"
        );
        MatcherAssert.assertThat(
            "the stored copy took the revocation of its only user id",
            ScopedKeyringContract.revokedUserIds(keyring.all().get(0).armored()),
            new IsEqual<>(List.of("later@example.com"))
        );
        MatcherAssert.assertThat(
            "and verifies nothing any more",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    /**
     * Reading user id revocations makes no stored key valid that was
     * refused before. Rows added by hand on 2.2.20 kept every signature, so
     * a newer certification of a revoked user id that says the primary key
     * only certifies still refuses it, though an older user id lets it sign.
     */
    @Test
    public void storedKeyRefusedBeforeStaysRefused() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.generate("signs@example.com")
            .withUserId("narrow@example.com", KeyFlags.CERTIFY_OTHER, true);
        this.store(keyring, ScopedKeyringContract.trustedRow(key));
        MatcherAssert.assertThat(
            "the primary key, whose newest certification says it only certifies, verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    /**
     * A revocation made by a key's designated revoker is kept when the key is
     * stored. It revokes the key once the scope holds the revoker's key, in
     * any state, as GnuPG applies it once the revoker's key is in the
     * keyring. Until then it is ignored, with a {@code WARN} when the key is
     * stored, naming the revoker.
     */
    @Test
    public void designatedRevokerInScopeRevokes() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("revocable@example.com", revoker);
        keyring.add(ScopedKeyringContract.SCOPE, key.armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a key that names a revoker verifies",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.offer(
                ScopedKeyringContract.SCOPE, key.revokedBy(revoker).armored(), "a later request"
            );
            MatcherAssert.assertThat(
                "the revocation by a revoker the scope does not hold is logged once",
                logs.records().stream()
                    .filter(rec -> "revocation_key_missing".equals(rec.reason()))
                    .map(rec -> List.of(rec.level().name(), rec.action()))
                    .collect(Collectors.toList()),
                new IsEqual<>(List.of(List.of("WARN", "pgp_key_revocation")))
            );
            MatcherAssert.assertThat(
                "naming the revoker",
                logs.records().stream()
                    .filter(rec -> "revocation_key_missing".equals(rec.reason()))
                    .allMatch(rec -> rec.message().contains(revoker.fingerprint())),
                new IsEqual<>(true)
            );
        }
        MatcherAssert.assertThat(
            "the stored copy keeps the revocation",
            ScopedKeyringContract.revocationsBy(keyring.all().get(0).armored(), revoker.keyId()),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the key verifies while the scope does not hold the revoker's key",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the revoker's key is stored pending",
            keyring.offer(ScopedKeyringContract.SCOPE, revoker.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and the key is revoked",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    /**
     * A revoker's key in the same block revokes as well: a row added by hand
     * on 2.2.20 may hold several keys.
     */
    @Test
    public void designatedRevokerInSameBlockRevokes() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("block-revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("block@example.com", revoker)
            .revokedBy(revoker);
        final byte[] block = TestPgpKeys.block(key, revoker);
        this.store(
            keyring, ScopedKeyringContract.handAdded(key.keyIdHex(), key.fingerprint(), block)
        );
        MatcherAssert.assertThat(
            "the revoked key verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN)).verify(
                ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the block gives the revoker's key alone",
            ArmoredKey.keys(new String(block, StandardCharsets.US_ASCII)).keySet(),
            new IsEqual<>(Set.of(revoker.keyId()))
        );
    }

    /**
     * A key a revoker in the scope revoked is not pinned, even when the
     * scope has no trusted key.
     */
    @Test
    public void keyRevokedByRevokerInScopeNotPinned() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("pending-revoker@example.com");
        this.store(keyring, ScopedKeyringContract.row(revoker, "pending"));
        final TestPgpKeys key = TestPgpKeys.withRevoker("unpinned@example.com", revoker)
            .revokedBy(revoker);
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "the revoked key is stored pending",
                keyring.offer(
                    ScopedKeyringContract.SCOPE, key.armored(), ScopedKeyringContract.ASKED
                ),
                new IsEqual<>(ScopedKeyring.Trust.PENDING)
            );
            MatcherAssert.assertThat(
                "logged as unusable, its revoker is not missing",
                logs.records().stream()
                    .map(rec -> rec.action() + "/" + rec.reason())
                    .collect(Collectors.toList()),
                new IsEqual<>(List.of("pgp_key_unusable/null"))
            );
        }
        MatcherAssert.assertThat(
            "the scope has no trusted key",
            keyring.trustedKeys(ScopedKeyringContract.SCOPE),
            new IsEqual<>(List.of())
        );
    }

    /**
     * A revocation that names the designated revoker but does not verify
     * over the key, one made before the revoker's key was created, and one
     * made by a key that is not a designated revoker revoke nothing; the
     * last is not even kept.
     */
    @Test
    public void revocationThatDoesNotVerifyIsIgnored() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("true-revoker@example.com");
        final TestPgpKeys stranger = TestPgpKeys.generate("stranger@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("kept-valid@example.com", revoker);
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker)
            .revokedBy(revoker);
        MatcherAssert.assertThat(
            "the revoker's key is pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, revoker.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.add(
                ScopedKeyringContract.SCOPE,
                key.withRevocationsOf(other)
                    .revokedBy(revoker, Instant.now().minus(Duration.ofDays(1)))
                    .revokedBy(stranger)
                    .armored(),
                null, "admin"
            );
            MatcherAssert.assertThat(
                "no revoker is missing",
                logs.reasons(),
                new IsEqual<>(List.of())
            );
        }
        MatcherAssert.assertThat(
            "the key verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        final String stored = ScopedKeyringContract.find(keyring.all(), key.keyIdHex()).armored();
        MatcherAssert.assertThat(
            "the revocations naming the revoker are kept, the stranger's is not",
            List.of(
                ScopedKeyringContract.revocationsBy(stored, revoker.keyId()),
                ScopedKeyringContract.revocationsBy(stored, stranger.keyId())
            ),
            new IsEqual<>(List.of(2, 0))
        );
    }

    /**
     * A copy of a key keeps at most eight revocations by designated revokers:
     * nobody can grow a stored key with signatures that only the revoker's
     * key could tell apart. A copy offered again changes nothing.
     */
    @Test
    public void designatedRevocationsAreBounded() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("busy-revoker@example.com");
        TestPgpKeys key = TestPgpKeys.withRevoker("flooded@example.com", revoker);
        final Instant now = Instant.now();
        for (int idx = 0; idx < 10; idx += 1) {
            key = key.revokedBy(revoker, now.plusSeconds(idx));
        }
        keyring.add(ScopedKeyringContract.SCOPE, key.armored(), null, "admin");
        MatcherAssert.assertThat(
            "eight are kept",
            ScopedKeyringContract.revocationsBy(keyring.all().get(0).armored(), revoker.keyId()),
            new IsEqual<>(8)
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.offer(ScopedKeyringContract.SCOPE, key.armored(), "a later request");
            MatcherAssert.assertThat(
                "the same copy offered again changes nothing",
                logs.actions(),
                new IsEqual<>(List.of())
            );
        }
    }

    @Test
    public void collidingKeyNotTrusted() {
        final ScopedKeyring keyring = this.keyring();
        final String stored = "0123456789ABCDEF0123456789ABCDEF01234567";
        // Another key, trusted under the id of the first one: what the
        // keyring holds when a key's 64-bit id collides with first's.
        this.store(
            keyring,
            new ScopedKeyring.ScopedKey(
                ScopedKeyringContract.SCOPE, first.keyIdHex(), stored,
                new String(second.armored(), StandardCharsets.US_ASCII),
                "trusted", null, "admin", Instant.now(), null
            )
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "a different key under the id of a stored one waits",
                keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED),
                new IsEqual<>(ScopedKeyring.Trust.PENDING)
            );
            MatcherAssert.assertThat(
                "the collision is logged",
                logs.actions(),
                new IsIterableContaining<>(new IsEqual<>("pgp_key_id_collision"))
            );
        }
        MatcherAssert.assertThat(
            "the offered key is not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        MatcherAssert.assertThat(
            "its signature is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "and the stored key is kept",
            keyring.all().stream().map(ScopedKeyring.ScopedKey::fingerprint)
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(stored))
        );
    }

    /**
     * On 2.2.20 a Maven key was added by hand: a row keyed by the id that
     * signs, holding the whole block, which could hold several keys. Such a
     * row trusts only its own key, with its subkeys: never another key of the
     * same block.
     */
    @Test
    public void rowOfABlockTrustsOnlyItsOwnKey() {
        final ScopedKeyring keyring = this.keyring();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                second.keyIdHex(), second.fingerprint(), TestPgpKeys.block(first, second)
            )
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the row's own key verifies",
            verifier.verify(ScopedKeyringContract.DATA, second.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the other key of the block does not",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "and the scope does not know it",
            keyring.trust(ScopedKeyringContract.MAVEN, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
    }

    /**
     * A row added by hand on 2.2.20 under the id of a subkey trusts that
     * subkey only, not its primary key, as 2.2.20 did: it looked a key up by
     * the id that signed.
     */
    @Test
    public void subkeyRowTrustsOnlyTheSubkey() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(both.signingKeyId()), ScopedKeyringContract.OTHER, both.armored()
            )
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the subkey verifies",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "its primary key does not",
            verifier.verify(
                ScopedKeyringContract.DATA, both.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    /**
     * A key 2.2.21 stores, one key under the id of its primary key, still
     * verifies through its signing subkey.
     */
    @Test
    public void keyAddedNowVerifiesThroughItsSubkey() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        keyring.add(ScopedKeyringContract.MAVEN, both.armored(), null, "admin");
        MatcherAssert.assertThat(
            "the subkey verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    /**
     * Dropping a key added by hand on 2.2.20 under the id of its primary key
     * and of its subkey removes both rows: the subkey's row would trust the
     * subkey of the dropped key.
     */
    @Test
    public void dropRemovesTheRowsOfItsSubkeys() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.storedPerKey(keyring, both);
        keyring.add(ScopedKeyringContract.MAVEN, first.armored(), null, "admin");
        MatcherAssert.assertThat(
            "the key is dropped with its subkey's row",
            keyring.drop(ScopedKeyringContract.MAVEN, both.keyIdHex(), false, "admin")
                .removed(),
            new IsEqual<>(
                List.of(both.keyIdHex(), TestPgpKeys.hex(both.signingKeyId())).stream()
                    .sorted().collect(Collectors.toList())
            )
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "its subkey no longer verifies",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "nor does its primary key",
            verifier.verify(
                ScopedKeyringContract.DATA, both.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "only the other key is left",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(first.keyIdHex()))
        );
    }

    /**
     * A revoked copy an admin adds of a key stored per key and per subkey,
     * as rows added by hand on 2.2.20 are: the join drops the old rows of
     * the key's subkeys, as a drop would, so its subkey verifies nothing
     * either. Other keys stay.
     */
    @Test
    public void revokedCopyDropsTheOldRowsOfItsKeys() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.storedPerKey(keyring, both);
        keyring.add(ScopedKeyringContract.MAVEN, first.armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the subkey verifies before",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        keyring.add(ScopedKeyringContract.MAVEN, both.revoked().armored(), "revoked", "admin");
        MatcherAssert.assertThat(
            "no row keeps trusting the subkey of the revoked key",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the old row of the subkey is gone, the key's own row and the other key stay",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(both.keyIdHex(), first.keyIdHex()).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
    }

    /**
     * A revoked copy of a key the scope holds only in an old row under its
     * subkey's id: the key is stored with the revocation and the old row is
     * dropped, so the subkey verifies nothing.
     */
    @Test
    public void revokedCopyDropsAnOldSubkeyRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(both.signingKeyId()), ScopedKeyringContract.OTHER, both.armored()
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, both.revoked().armored(), "revoked", "admin");
        MatcherAssert.assertThat(
            "the subkey verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the key is held under its own id only",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(both.keyIdHex()))
        );
    }

    /**
     * A revoked copy of a key whose old subkey row also holds the key of its
     * designated revoker, the only copy of it in the scope: dropping that
     * row would drop the revoker's key and so the revocation, and the key
     * would verify again. The add changes nothing and is refused.
     */
    @Test
    public void revokedCopyKeepsTheOldRowThatHoldsItsRevoker() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key =
            TestPgpKeys.withRevoker("revoked@example.com", revoker).withNewSubkey();
        keyring.add(ScopedKeyringContract.MAVEN, key.armored(), null, "admin");
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(key.signingKeyId()), ScopedKeyringContract.OTHER,
                TestPgpKeys.block(key, revoker)
            )
        );
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        final PgpVerifier.Result primary = verifier.verify(
            ScopedKeyringContract.DATA, key.signWithPrimary(ScopedKeyringContract.DATA)
        );
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.add(
                ScopedKeyringContract.MAVEN, key.revokedBy(revoker).armored(), "revoked", "admin"
            ),
            "the add is refused"
        );
        MatcherAssert.assertThat(
            "the refusal names the key that would verify again",
            refused.keys(), new IsEqual<>(List.of(key.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the primary key verifies no more than before",
            verifier.verify(
                ScopedKeyringContract.DATA, key.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(primary)
        );
    }

    /**
     * A revoked copy of a key the scope holds only in an old subkey row that
     * also holds the key of its designated revoker: storing the key and
     * dropping the row would make its primary key verify, which it does not
     * now. The add changes nothing and is refused, naming the old row as
     * the row to drop first (the key has no row under its own id to drop).
     * Dropping that row takes the key out of the scope: neither its primary
     * key nor its subkey verifies.
     */
    @Test
    public void revokedCopyKeepsAnOldSubkeyRowThatHoldsItsRevoker() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key =
            TestPgpKeys.withRevoker("revoked@example.com", revoker).withNewSubkey();
        final String sub = TestPgpKeys.hex(key.signingKeyId());
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                sub, ScopedKeyringContract.OTHER, TestPgpKeys.block(key, revoker)
            )
        );
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.add(
                ScopedKeyringContract.MAVEN, key.revokedBy(revoker).armored(), "revoked", "admin"
            ),
            "the add is refused"
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the primary key does not verify",
            verifier.verify(
                ScopedKeyringContract.DATA, key.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the refusal names the old row to drop first",
            List.of(refused.keys(), refused.rows()),
            new IsEqual<>(List.of(List.of(key.keyIdHex()), List.of(sub)))
        );
        MatcherAssert.assertThat(
            "the old row is dropped",
            keyring.drop(ScopedKeyringContract.MAVEN, sub, false, "admin").removed(),
            new IsEqual<>(List.of(sub))
        );
        MatcherAssert.assertThat(
            "then neither the primary key nor the subkey verifies",
            List.of(
                verifier.verify(
                    ScopedKeyringContract.DATA, key.signWithPrimary(ScopedKeyringContract.DATA)
                ),
                verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA))
            ),
            new IsEqual<>(
                List.of(PgpVerifier.Result.UNTRUSTED_KEY, PgpVerifier.Result.UNTRUSTED_KEY)
            )
        );
    }

    /**
     * A revoked copy of a key whose old subkey row holds the only copy in
     * the scope of another key's designated revoker: dropping that row
     * would let the other, revoked key verify again. The add changes nothing
     * and is refused.
     */
    @Test
    public void revokedCopyKeepsTheOldRowThatHoldsAnotherKeysRevoker() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker);
        final TestPgpKeys key = TestPgpKeys.generate("key@example.com").withNewSubkey();
        keyring.add(ScopedKeyringContract.MAVEN, key.armored(), null, "admin");
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(key.signingKeyId()), ScopedKeyringContract.OTHER,
                TestPgpKeys.block(key, revoker)
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, other.revokedBy(revoker).armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the other key is revoked before",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.add(ScopedKeyringContract.MAVEN, key.revoked().armored(), "revoked", "admin"),
            "the add is refused"
        );
        MatcherAssert.assertThat(
            "the refusal names the other key",
            refused.keys(), new IsEqual<>(List.of(other.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the other key stays revoked",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
    }

    /**
     * A drop never lets a revoked key verify again. Dropping a key takes its
     * old subkey row along; when that row holds the only copy in the scope
     * of another key's designated revoker, the other, revoked key would
     * verify again. The drop changes nothing and names the other key's row
     * to drop first. Once that row is gone, the drop goes through, and
     * nothing verifies again.
     */
    @Test
    public void dropThatWouldUnrevokeIsRefused() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker);
        final TestPgpKeys key = TestPgpKeys.generate("key@example.com").withNewSubkey();
        final String sub = TestPgpKeys.hex(key.signingKeyId());
        keyring.add(ScopedKeyringContract.MAVEN, key.armored(), null, "admin");
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                sub, ScopedKeyringContract.OTHER, TestPgpKeys.block(key, revoker)
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, other.revokedBy(revoker).armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.drop(ScopedKeyringContract.MAVEN, key.keyIdHex(), false, "admin"),
            "the drop is refused"
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the other key stays revoked",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the refusal names the other key, and its row to drop first",
            List.of(refused.keys(), refused.rows()),
            new IsEqual<>(List.of(List.of(other.keyIdHex()), List.of(other.keyIdHex())))
        );
        MatcherAssert.assertThat(
            "the row named is dropped",
            keyring.drop(ScopedKeyringContract.MAVEN, other.keyIdHex(), false, "admin").removed(),
            new IsEqual<>(List.of(other.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "then the key is dropped with its old row",
            keyring.drop(ScopedKeyringContract.MAVEN, key.keyIdHex(), false, "admin").removed(),
            new IsEqual<>(
                List.of(key.keyIdHex(), sub).stream().sorted().collect(Collectors.toList())
            )
        );
        MatcherAssert.assertThat(
            "and nothing verifies again",
            List.of(
                verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
                verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
                verifier.verify(
                    ScopedKeyringContract.DATA, key.signWithPrimary(ScopedKeyringContract.DATA)
                )
            ),
            new IsEqual<>(
                List.of(
                    PgpVerifier.Result.UNTRUSTED_KEY, PgpVerifier.Result.UNTRUSTED_KEY,
                    PgpVerifier.Result.UNTRUSTED_KEY
                )
            )
        );
    }

    /**
     * Adding a key again over its own row, when that row holds a whole
     * block, keeps the key alone and so takes the other keys of the block
     * out of the scope. When one of them is the only copy in the scope of a
     * designated revoker, a key it revoked would verify again: the add
     * changes nothing and names the revoked key's row to drop first. Once
     * that row is gone, the key is added again.
     */
    @Test
    public void addOverABlockHoldingAnotherKeysRevokerIsRefused() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("key@example.com", revoker);
        final TestPgpKeys other = TestPgpKeys.withRevoker("other@example.com", revoker);
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                key.keyIdHex(), key.fingerprint(), TestPgpKeys.block(key, revoker)
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, other.revokedBy(revoker).armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the other key is revoked before",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.add(ScopedKeyringContract.MAVEN, key.armored(), "again", "admin"),
            "the add is refused"
        );
        MatcherAssert.assertThat(
            "the other key stays revoked",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the refusal names the other key, and its row to drop first",
            List.of(refused.keys(), refused.rows()),
            new IsEqual<>(List.of(List.of(other.keyIdHex()), List.of(other.keyIdHex())))
        );
        keyring.drop(ScopedKeyringContract.MAVEN, other.keyIdHex(), false, "admin");
        keyring.add(ScopedKeyringContract.MAVEN, key.armored(), "again", "admin");
        MatcherAssert.assertThat(
            "once that row is gone, the key is added again, alone in its row",
            ArmoredKey.fingerprints(
                ScopedKeyringContract.find(keyring.all(), key.keyIdHex()).armored()
            ),
            new IsEqual<>(Set.of(key.fingerprint()))
        );
    }

    /**
     * A revoked copy of a key whose own row holds a whole block with the key
     * of its designated revoker, the only copy in the scope: the join keeps
     * the key alone, so the revoker's key would leave the scope, the
     * revocation could no longer be verified, and the key would verify. The
     * add changes nothing and names the key's own row to drop first; the
     * key verifies no more than before.
     */
    @Test
    public void revokedCopyOverABlockHoldingItsRevokerIsRefused() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys revoker = TestPgpKeys.generate("revoker@example.com");
        final TestPgpKeys key = TestPgpKeys.withRevoker("key@example.com", revoker);
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                key.keyIdHex(), key.fingerprint(), TestPgpKeys.block(key, revoker)
            )
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        final PgpVerifier.Result was =
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA));
        final List<ScopedKeyring.ScopedKey> before = keyring.all();
        final ScopedKeyring.Widening refused = Assertions.assertThrows(
            ScopedKeyring.Widening.class,
            () -> keyring.add(
                ScopedKeyringContract.MAVEN, key.revokedBy(revoker).armored(), "revoked", "admin"
            ),
            "the add is refused"
        );
        MatcherAssert.assertThat(
            "nothing changed", keyring.all(), new IsEqual<>(before)
        );
        MatcherAssert.assertThat(
            "the key verifies no more than before",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(was)
        );
        MatcherAssert.assertThat(
            "the refusal names the key, and its own row to drop first",
            List.of(refused.keys(), refused.rows()),
            new IsEqual<>(List.of(List.of(key.keyIdHex()), List.of(key.keyIdHex())))
        );
        keyring.drop(ScopedKeyringContract.MAVEN, key.keyIdHex(), false, "admin");
        MatcherAssert.assertThat(
            "once that row is dropped, the key verifies nothing",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    /**
     * A revoked key that binds another key's public signing subkey, without
     * its back-signature, as anyone can publish: the other key's old row
     * under that subkey's id is not the revoked key's, so it stays, and the
     * other key's subkey still verifies.
     */
    @Test
    public void revokedKeyBindingAForeignSubkeyLeavesItsOldRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys owner = TestPgpKeys.withSigningSubkey("owner@example.com");
        final TestPgpKeys binder = TestPgpKeys.generate("binder@example.com").withSubkeyOf(owner);
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(owner.signingKeyId()), ScopedKeyringContract.OTHER,
                owner.armored()
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, binder.revoked().armored(), "revoked", "admin");
        MatcherAssert.assertThat(
            "the other key's subkey still verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, owner.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the other key's old row stays",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(binder.keyIdHex(), TestPgpKeys.hex(owner.signingKeyId())).stream()
                    .sorted().collect(Collectors.toList())
            )
        );
    }

    /**
     * A key that binds another key's public signing subkey and revokes it:
     * the revocation is the binder's, and the other key's old row under that
     * subkey's id stays.
     */
    @Test
    public void keyRevokingAForeignSubkeyLeavesItsOldRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys owner = TestPgpKeys.withSigningSubkey("owner@example.com");
        final TestPgpKeys binder = TestPgpKeys.generate("binder@example.com").withSubkeyOf(owner)
            .withSubkeyRevoked(owner.signingKeyId());
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(owner.signingKeyId()), ScopedKeyringContract.OTHER,
                owner.armored()
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, binder.armored(), "binder", "admin");
        MatcherAssert.assertThat(
            "the other key's subkey still verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, owner.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the other key's old row stays",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(binder.keyIdHex(), TestPgpKeys.hex(owner.signingKeyId())).stream()
                    .sorted().collect(Collectors.toList())
            )
        );
    }

    /**
     * Dropping a key that binds another key's public signing subkey leaves
     * the other key's old row under that subkey's id: it is not the dropped
     * key's.
     */
    @Test
    public void dropOfAKeyBindingAForeignSubkeyLeavesItsOldRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys owner = TestPgpKeys.withSigningSubkey("owner@example.com");
        final TestPgpKeys binder = TestPgpKeys.generate("binder@example.com").withSubkeyOf(owner);
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(owner.signingKeyId()), ScopedKeyringContract.OTHER,
                owner.armored()
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, binder.armored(), "binder", "admin");
        MatcherAssert.assertThat(
            "only the binder's row goes",
            keyring.drop(ScopedKeyringContract.MAVEN, binder.keyIdHex(), false, "admin").removed(),
            new IsEqual<>(List.of(binder.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the other key's subkey still verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, owner.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    /**
     * A revoked copy of a key stored per key and per subkey drops the old
     * rows of that key only: another key's old rows stay, and its subkey
     * still verifies.
     */
    @Test
    public void revokedCopyLeavesAnotherKeysOldRows() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.generate("key@example.com").withNewSubkey();
        final TestPgpKeys other = TestPgpKeys.generate("other@example.com").withNewSubkey();
        this.storedPerKey(keyring, key);
        this.storedPerKey(keyring, other);
        keyring.add(ScopedKeyringContract.MAVEN, key.revoked().armored(), "revoked", "admin");
        MatcherAssert.assertThat(
            "the other key's subkey still verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "only the revoked key's old row goes",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(
                    key.keyIdHex(), other.keyIdHex(), TestPgpKeys.hex(other.signingKeyId())
                ).stream().sorted().collect(Collectors.toList())
            )
        );
    }

    /**
     * A copy that may sign leaves the old rows of the key as they are.
     */
    @Test
    public void addThatMaySignKeepsTheOldRows() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.storedPerKey(keyring, both);
        keyring.add(ScopedKeyringContract.MAVEN, both.armored(), "again", "admin");
        MatcherAssert.assertThat(
            "both rows stay",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(both.keyIdHex(), TestPgpKeys.hex(both.signingKeyId())).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
    }

    /**
     * A copy that revokes a subkey of a key stored per key and per subkey,
     * while its primary key stays valid: the join drops the old row of that
     * subkey, so the subkey verifies nothing, and the primary key still
     * verifies. Other keys stay.
     */
    @Test
    public void copyRevokingASubkeyDropsItsOldRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.storedPerKey(keyring, both);
        keyring.add(ScopedKeyringContract.MAVEN, first.armored(), null, "admin");
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the subkey verifies before",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        keyring.add(
            ScopedKeyringContract.MAVEN, both.withSubkeyRevoked().armored(), "subkey revoked",
            "admin"
        );
        MatcherAssert.assertThat(
            "no row keeps trusting the revoked subkey",
            verifier.verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the primary key still verifies",
            verifier.verify(
                ScopedKeyringContract.DATA, both.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the old row of the subkey is gone, the key's own row and the other key stay",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(
                List.of(both.keyIdHex(), first.keyIdHex()).stream().sorted()
                    .collect(Collectors.toList())
            )
        );
    }

    /**
     * A copy that revokes a subkey of a key the scope holds only in an old
     * row under that subkey's id: the key is stored under its own id with
     * the revocation and the old row is dropped.
     */
    @Test
    public void copyRevokingASubkeyDropsAnOldSubkeyRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(both.signingKeyId()), ScopedKeyringContract.OTHER, both.armored()
            )
        );
        keyring.add(
            ScopedKeyringContract.MAVEN, both.withSubkeyRevoked().armored(), "subkey revoked",
            "admin"
        );
        MatcherAssert.assertThat(
            "the subkey verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the key is held under its own id only",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(both.keyIdHex()))
        );
    }

    /**
     * Dropping the row of a subkey added by hand on 2.2.20 also removes the
     * row of its primary key, which trusts the subkey too: once dropped, the
     * subkey verifies nothing.
     */
    @Test
    public void dropOfASubkeyRowRemovesItsPrimaryKeyRow() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys both = TestPgpKeys.generate("both@example.com").withNewSubkey();
        this.storedPerKey(keyring, both);
        keyring.add(ScopedKeyringContract.MAVEN, first.armored(), null, "admin");
        MatcherAssert.assertThat(
            "the subkey is dropped with its primary key's row",
            keyring.drop(
                ScopedKeyringContract.MAVEN, TestPgpKeys.hex(both.signingKeyId()), false, "admin"
            ).removed().size(),
            new IsEqual<>(2)
        );
        MatcherAssert.assertThat(
            "it no longer verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, both.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "only the other key is left",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(first.keyIdHex()))
        );
    }

    /**
     * Dropping one key of a block added by hand on 2.2.20 keeps the other
     * key of the block trusted.
     */
    @Test
    public void dropOfOneKeyOfABlockKeepsTheOther() {
        final ScopedKeyring keyring = this.keyring();
        final byte[] block = TestPgpKeys.block(first, second);
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(first.keyIdHex(), first.fingerprint(), block)
        );
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(second.keyIdHex(), second.fingerprint(), block)
        );
        MatcherAssert.assertThat(
            "only the dropped key's row goes",
            keyring.drop(ScopedKeyringContract.MAVEN, first.keyIdHex(), false, "admin")
                .removed(),
            new IsEqual<>(List.of(first.keyIdHex()))
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the dropped key no longer verifies",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "the other key still does",
            verifier.verify(ScopedKeyringContract.DATA, second.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "and keeps its row",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(second.keyIdHex()))
        );
    }

    /**
     * Anyone can publish a key that binds the public subkey of a trusted key
     * under their own primary key. Dropping such a key, pending in a
     * {@code terraform:} scope, takes nothing else with it: two rows that
     * each hold one key under its primary key id never drop each other.
     */
    @Test
    public void dropOfAKeyBindingATrustedSubkeyKeepsTheTrustedKey() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys victim = TestPgpKeys.withSigningSubkey("victim@example.com");
        final TestPgpKeys crafted = TestPgpKeys.generate("crafted@example.com")
            .withSubkeyOf(victim);
        keyring.offer(ScopedKeyringContract.SCOPE, victim.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "the crafted key waits",
            keyring.offer(
                ScopedKeyringContract.SCOPE, crafted.armored(), ScopedKeyringContract.ASKED
            ),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "the crafted key is dropped alone",
            keyring.drop(ScopedKeyringContract.SCOPE, crafted.keyIdHex(), true, "admin")
                .removed(),
            new IsEqual<>(List.of(crafted.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "the trusted key keeps its row",
            ScopedKeyringContract.ids(keyring.all()), new IsEqual<>(List.of(victim.keyIdHex()))
        );
        MatcherAssert.assertThat(
            "and still verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, victim.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        final ScopedKeyring.Dropped last =
            keyring.drop(ScopedKeyringContract.SCOPE, victim.keyIdHex(), true, "admin");
        MatcherAssert.assertThat(
            "the trusted key, now the last, is kept by a drop that keeps trust",
            last.lastTrusted(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "which removes nothing", last.removed(), new IsEqual<>(List.of())
        );
    }

    /**
     * A signing subkey verifies only when its binding carries the subkey's
     * back-signature (RFC 4880 5.2.1, 5.2.3.26). Anyone can publish a key
     * that binds another key's public signing subkey: without the other
     * key's private subkey its binding carries no back-signature, or one the
     * subkey made for the other primary key. Such a key, pinned on first use
     * or added by an admin, gives the subkey nothing; its own primary key
     * still verifies.
     */
    @Test
    public void subkeyBoundWithoutItsBackSignatureVerifiesNothing() {
        final TestPgpKeys victim = TestPgpKeys.withSigningSubkey("victim@example.com");
        final TestPgpKeys bare = TestPgpKeys.generate("crafted@example.com")
            .withSubkeyOf(victim);
        final TestPgpKeys copied = TestPgpKeys.generate("copied@example.com")
            .withSubkeyOf(victim, true);
        MatcherAssert.assertThat(
            "one binding carries no back-signature, the other the copied one",
            List.of(
                bare.backSigned(victim.signingKeyId()), copied.backSigned(victim.signingKeyId())
            ),
            new IsEqual<>(List.of(false, true))
        );
        final ScopedKeyring pinned = this.keyring();
        MatcherAssert.assertThat(
            "the crafted key is pinned on first use: its primary key signs",
            pinned.offer(ScopedKeyringContract.SCOPE, bare.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        ScopedKeyringContract.subkeyOfAnotherKey(pinned, bare, victim, "a binding without one");
        final ScopedKeyring added = this.keyring();
        added.add(ScopedKeyringContract.SCOPE, copied.armored(), null, "admin");
        ScopedKeyringContract.subkeyOfAnotherKey(
            added, copied, victim, "a back-signature copied from the other key"
        );
    }

    /**
     * A key whose signing subkey carries its back-signature, as GnuPG
     * writes it, verifies through the subkey and is not logged.
     */
    @Test
    public void subkeyWithItsBackSignatureVerifies() {
        final ScopedKeyring keyring = this.keyring();
        MatcherAssert.assertThat(
            "the subkey of the test key carries its back-signature",
            subkeyed.backSigned(), new IsEqual<>(true)
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.offer(
                ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED
            );
            MatcherAssert.assertThat(
                "the subkey is trusted",
                keyring.trust(ScopedKeyringContract.SCOPE, subkeyed.signingKeyId()),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
            MatcherAssert.assertThat(
                "its signature verifies",
                new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE))
                    .verify(ScopedKeyringContract.DATA, subkeyed.sign(ScopedKeyringContract.DATA)),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "and no subkey is left out",
                logs.reasons(), new IsEqual<>(List.of())
            );
        }
    }

    /**
     * A subkey for encryption only needs no back-signature, as GnuPG writes
     * none for it: the key is pinned, its primary key verifies, and nothing
     * is logged about the subkey.
     */
    @Test
    public void encryptionSubkeyNeedsNoBackSignature() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys plain =
            TestPgpKeys.withSubkey("plain@example.com", TestPgpKeys.Subkey.ENCRYPTION);
        MatcherAssert.assertThat(
            "the encryption subkey carries no back-signature",
            plain.backSigned(), new IsEqual<>(false)
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "the key is pinned",
                keyring.offer(
                    ScopedKeyringContract.SCOPE, plain.armored(), ScopedKeyringContract.ASKED
                ),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
            MatcherAssert.assertThat(
                "its primary key verifies",
                new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                    ScopedKeyringContract.DATA, plain.signWithPrimary(ScopedKeyringContract.DATA)
                ),
                new IsEqual<>(PgpVerifier.Result.VERIFIED)
            );
            MatcherAssert.assertThat(
                "and nothing is logged about the subkey",
                logs.reasons(), new IsEqual<>(List.of())
            );
        }
    }

    /**
     * An old key may bind an encryption subkey with no key flags. A subkey
     * whose algorithm cannot sign needs no back-signature and is not
     * reported.
     */
    @Test
    public void encryptionSubkeyWithoutKeyFlagsIsNotReported() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.generate("old@example.com").withFlaglessSubkey(true);
        this.store(keyring, ScopedKeyringContract.trustedRow(key));
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "the primary key stays trusted",
                keyring.trust(ScopedKeyringContract.SCOPE, key.keyId()),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
            MatcherAssert.assertThat(
                "no back-signature is asked of a subkey that cannot sign",
                logs.reasons(), Matchers.not(Matchers.hasItem("subkey_not_cross_certified"))
            );
        }
    }

    /**
     * A subkey bound with no key flags may sign when its algorithm can: it
     * needs its back-signature like any signing subkey.
     */
    @Test
    public void signingCapableSubkeyWithoutKeyFlagsNeedsItsBackSignature() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys key = TestPgpKeys.generate("rsa@example.com").withFlaglessSubkey(false);
        this.store(keyring, ScopedKeyringContract.trustedRow(key));
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.trust(ScopedKeyringContract.SCOPE, key.keyId());
            MatcherAssert.assertThat(
                "the RSA subkey without its back-signature is reported",
                logs.reasons(), Matchers.hasItem("subkey_not_cross_certified")
            );
        }
    }

    /**
     * A scope is read again after each change and, on a cluster node, every
     * cache period: the same key is reported once per process, with the
     * remedy, not on every read.
     */
    @Test
    public void subkeyWithoutBackSignatureIsLoggedOncePerProcess() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys victim = TestPgpKeys.withSigningSubkey("victim@example.com");
        final TestPgpKeys crafted = TestPgpKeys.generate("crafted@example.com")
            .withSubkeyOf(victim);
        this.store(keyring, ScopedKeyringContract.trustedRow(crafted));
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.trust(ScopedKeyringContract.SCOPE, crafted.keyId());
            this.store(
                keyring,
                ScopedKeyringContract.trustedRow(TestPgpKeys.generate("other@example.com"))
            );
            MatcherAssert.assertThat(
                "the scope is read again",
                keyring.trust(ScopedKeyringContract.SCOPE, victim.signingKeyId()),
                new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
            );
            final List<Capture.Record> warned = logs.records().stream()
                .filter(rec -> "subkey_not_cross_certified".equals(rec.reason()))
                .collect(Collectors.toList());
            MatcherAssert.assertThat("one record in this process", warned.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "the remedy: the subkey's owner cross-certifies it",
                warned.get(0).message(), new StringContains("cross-certify")
            );
        }
    }

    /**
     * A trusted row of a key in the test scope.
     *
     * @param key Key
     * @return Row
     */
    private static ScopedKeyring.ScopedKey trustedRow(final TestPgpKeys key) {
        return new ScopedKeyring.ScopedKey(
            ScopedKeyringContract.SCOPE, key.keyIdHex(), key.fingerprint(),
            new String(key.armored(), StandardCharsets.US_ASCII), "trusted",
            ScopedKeyringContract.ASKED, "first-use", Instant.now(), null
        );
    }

    /**
     * A stored key, pinned or added before back-signatures were required,
     * keeps its primary key; its signing subkey without a back-signature is
     * left out with a {@code WARN} on the load of its scope, naming the
     * scope, the key and the subkey.
     */
    @Test
    public void subkeyWithoutBackSignatureIsLoggedOncePerLoad() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys victim = TestPgpKeys.withSigningSubkey("victim@example.com");
        final TestPgpKeys crafted = TestPgpKeys.generate("crafted@example.com")
            .withSubkeyOf(victim);
        final String subkey = TestPgpKeys.hex(victim.signingKeyId());
        this.store(
            keyring,
            new ScopedKeyring.ScopedKey(
                ScopedKeyringContract.SCOPE, crafted.keyIdHex(), crafted.fingerprint(),
                new String(crafted.armored(), StandardCharsets.US_ASCII), "trusted",
                ScopedKeyringContract.ASKED, "first-use", Instant.now(), null
            )
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "the primary key stays trusted",
                keyring.trust(ScopedKeyringContract.SCOPE, crafted.keyId()),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
            MatcherAssert.assertThat(
                "the subkey is left out",
                keyring.trust(ScopedKeyringContract.SCOPE, victim.signingKeyId()),
                new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
            );
            final List<Capture.Record> warned = logs.records().stream()
                .filter(rec -> "subkey_not_cross_certified".equals(rec.reason()))
                .collect(Collectors.toList());
            MatcherAssert.assertThat(
                "one record for the load of the scope", warned.size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "at WARN", warned.get(0).level(), new IsEqual<>(Level.WARN)
            );
            MatcherAssert.assertThat(
                "as a read of the stored key", warned.get(0).action(),
                new IsEqual<>("pgp_key_read")
            );
            MatcherAssert.assertThat(
                "naming the scope, the key and the subkey",
                List.of(
                    warned.get(0).message().contains(ScopedKeyringContract.SCOPE),
                    warned.get(0).message().contains(crafted.keyIdHex()),
                    warned.get(0).message().contains(subkey)
                ),
                new IsEqual<>(List.of(true, true, true))
            );
        }
    }

    /**
     * 2.2.20 looked a key up by its id written as 16 upper-case hex digits, so
     * a row added by hand under another spelling of the id trusted nothing.
     * It still trusts nothing.
     */
    @Test
    public void rowNotKeyedByUpperCaseHexTrustsNothing() {
        final ScopedKeyring keyring = this.keyring();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                first.keyIdHex().toLowerCase(Locale.ROOT), first.fingerprint(), first.armored()
            )
        );
        MatcherAssert.assertThat(
            "the key does not verify",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN))
                .verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "and the scope does not know it",
            keyring.trust(ScopedKeyringContract.MAVEN, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
    }

    /**
     * A drop that keeps the trusted keys of a scope removes nothing when the
     * rows it would remove hold every trusted key of the scope, also when
     * the dropped row is pending and only a row it takes along is trusted.
     * The keyring decides under the lock of the scope, so two such drops at
     * the same moment cannot both pass.
     */
    @Test
    public void dropKeepingTrustRefusesToRemoveTheLastTrustedKey() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys signer = TestPgpKeys.withSigningSubkey("signer@example.com");
        keyring.add(ScopedKeyringContract.SCOPE, signer.armored(), null, "admin");
        final String sub = TestPgpKeys.hex(signer.signingKeyId());
        this.store(
            keyring,
            new ScopedKeyring.ScopedKey(
                ScopedKeyringContract.SCOPE, sub, ScopedKeyringContract.OTHER,
                new String(signer.armored(), StandardCharsets.US_ASCII), "pending", null,
                "admin", Instant.now(), null
            )
        );
        final ScopedKeyring.Dropped refused =
            keyring.drop(ScopedKeyringContract.SCOPE, sub, true, "admin");
        MatcherAssert.assertThat(
            "the drop is refused", refused.lastTrusted(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and removes nothing", refused.removed(), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "both rows stay",
            ScopedKeyringContract.ids(keyring.all()),
            new IsEqual<>(List.of(signer.keyIdHex(), sub).stream().sorted()
                .collect(Collectors.toList()))
        );
        keyring.add(ScopedKeyringContract.SCOPE, first.armored(), null, "admin");
        final ScopedKeyring.Dropped done =
            keyring.drop(ScopedKeyringContract.SCOPE, sub, true, "admin");
        MatcherAssert.assertThat(
            "with another trusted key left, the drop goes ahead",
            done.lastTrusted(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and removes both rows",
            done.removed(),
            new IsEqual<>(List.of(signer.keyIdHex(), sub).stream().sorted()
                .collect(Collectors.toList()))
        );
    }

    /**
     * An admin adds a key again over the row added by hand on 2.2.20 for it,
     * holding a block of several keys: the row keeps that key alone, joined
     * with what the block held of it.
     */
    @Test
    public void addOverARowOfABlockKeepsItsOwnKey() {
        final ScopedKeyring keyring = this.keyring();
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                first.keyIdHex(), first.fingerprint(), TestPgpKeys.block(first, second)
            )
        );
        keyring.add(ScopedKeyringContract.MAVEN, first.armored(), "again", "admin");
        final ScopedKeyring.ScopedKey row = keyring.all().get(0);
        MatcherAssert.assertThat(
            "the row holds one key now",
            ArmoredKey.parse(row.armored().getBytes(StandardCharsets.US_ASCII)).fingerprint(),
            new IsEqual<>(first.fingerprint())
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.MAVEN));
        MatcherAssert.assertThat(
            "the key verifies",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the other key of the block does not",
            verifier.verify(ScopedKeyringContract.DATA, second.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    @Test
    public void changeShowsAtOnce() {
        final ScopedKeyring keyring = this.keyring();
        MatcherAssert.assertThat(
            "the key is unknown before",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "the scope has no mark before",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.unsignedWaiting(ScopedKeyringContract.SCOPE, ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "a key the keyring pinned is trusted at once",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "a mark the keyring set shows at once",
            keyring.mark(ScopedKeyringContract.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
    }

    @Test
    public void subkeySignatureResolvesToStoredKey() {
        final ScopedKeyring keyring = this.keyring();
        MatcherAssert.assertThat(
            "the test key signs with a subkey",
            subkeyed.signingKeyId(),
            new IsNot<>(new IsEqual<>(subkeyed.keyId()))
        );
        keyring.offer(ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "the subkey of a trusted key is trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, subkeyed.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "a signature made with the subkey verifies",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, subkeyed.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "the key is stored under the id of its primary key",
            ScopedKeyringContract.ids(keyring.trustedKeys(ScopedKeyringContract.SCOPE)),
            new IsEqual<>(List.of(subkeyed.keyIdHex()))
        );
    }

    @Test
    public void subkeyOfPendingKeyIsPending() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "the subkey of a pending key is pending",
            keyring.trust(ScopedKeyringContract.SCOPE, subkeyed.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and its signature is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, subkeyed.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void offerRecordsFirstUse() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        final ScopedKeyring.ScopedKey key = keyring.all().get(0);
        MatcherAssert.assertThat(
            "the key is stored in its scope", key.scope(),
            new IsEqual<>(ScopedKeyringContract.SCOPE)
        );
        MatcherAssert.assertThat(
            "under the id of its primary key", key.keyIdHex(), new IsEqual<>(first.keyIdHex())
        );
        MatcherAssert.assertThat(
            "with a fingerprint of 40 hex digits",
            key.fingerprint().matches("[0-9A-F]{40}"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat("as trusted", key.state(), new IsEqual<>("trusted"));
        MatcherAssert.assertThat(
            "uploaded by the first use", key.uploadedBy(), new IsEqual<>("first-use")
        );
        MatcherAssert.assertThat(
            "for the request that offered it", key.requestedFor(),
            new IsEqual<>(ScopedKeyringContract.ASKED)
        );
        MatcherAssert.assertThat(
            "with the time it was stored", key.uploadedAt() != null, new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and an armored key that can be read again",
            ArmoredKey.parse(key.armored().getBytes(StandardCharsets.US_ASCII)).keyIdHex(),
            new IsEqual<>(first.keyIdHex())
        );
    }

    @Test
    public void invalidArmorRejected() {
        final ScopedKeyring keyring = this.keyring();
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.offer(
                ScopedKeyringContract.SCOPE,
                "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nnot a key\n".getBytes(
                    StandardCharsets.US_ASCII
                ),
                ScopedKeyringContract.ASKED
            ),
            "data that is not a public key is refused"
        );
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.add(
                ScopedKeyringContract.SCOPE, new byte[0], "nothing", "admin"
            ),
            "and is not added by an admin either"
        );
        MatcherAssert.assertThat(
            "nothing is stored", keyring.all(), new IsEqual<>(List.of())
        );
    }

    @Test
    public void addTrustsAKey() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED);
        keyring.add(ScopedKeyringContract.SCOPE, second.armored(), "release key", "admin");
        MatcherAssert.assertThat(
            "a key an admin adds is trusted beside the pinned one",
            keyring.trust(ScopedKeyringContract.SCOPE, second.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        keyring.add("Maven", subkeyed.armored(), "a maven key", "admin");
        final ScopedKeyring.ScopedKey maven =
            keyring.trustedKeys("maven").get(0);
        MatcherAssert.assertThat(
            "an added key names who added it", maven.uploadedBy(), new IsEqual<>("admin")
        );
        MatcherAssert.assertThat(
            "and is trusted in its own scope only",
            keyring.trust(ScopedKeyringContract.SCOPE, subkeyed.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
    }

    /**
     * A copy an admin adds of a stored key, that verifies nothing once
     * joined with the stored copy, keeps the row's state: a trusted key
     * stays trusted and verifies nothing, a pending key stays pending.
     */
    @Test
    public void addedCopyThatVerifiesNothingKeepsTheState() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys pinned = TestPgpKeys.generate("pinned@example.com");
        final TestPgpKeys waiting = TestPgpKeys.generate("waiting@example.com");
        keyring.offer(ScopedKeyringContract.SCOPE, pinned.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, waiting.armored(), ScopedKeyringContract.ASKED);
        keyring.add(
            ScopedKeyringContract.SCOPE, pinned.withUserIdRevoked().armored(), "revoked", "admin"
        );
        keyring.add(ScopedKeyringContract.SCOPE, waiting.revoked().armored(), "revoked", "admin");
        MatcherAssert.assertThat(
            "the trusted key stays trusted, the pending key pending",
            List.of(pinned.keyIdHex(), waiting.keyIdHex()).stream()
                .map(
                    id -> keyring.all().stream().filter(row -> row.keyIdHex().equals(id))
                        .map(ScopedKeyring.ScopedKey::state).findFirst().orElse("gone")
                )
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(ScopeSnapshot.TRUSTED, ScopeSnapshot.PENDING))
        );
        MatcherAssert.assertThat(
            "both took the revocations of the copies added",
            keyring.all().stream().map(row -> ArmoredKey.usable(row.armored()))
                .collect(Collectors.toList()),
            new IsEqual<>(List.of(false, false))
        );
        MatcherAssert.assertThat(
            "the trusted key verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, pinned.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void reofferWithExtendedExpiryRefreshesPin() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, expiring.armored(), ScopedKeyringContract.ASKED);
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        final byte[] late = expiring.sign(
            ScopedKeyringContract.DATA, ScopedKeyringContract.CREATED.plus(Duration.ofDays(2))
        );
        MatcherAssert.assertThat(
            "a signature made after the pinned copy expired is refused",
            verifier.verify(ScopedKeyringContract.DATA, late),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "the copy with a later expiry is the pinned key",
            keyring.offer(
                ScopedKeyringContract.SCOPE, expiring.extended(Duration.ofDays(10)).armored(),
                "a later request"
            ),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "the pin took the later expiry",
            verifier.verify(ScopedKeyringContract.DATA, late),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "a signature made after the later expiry is still refused",
            verifier.verify(
                ScopedKeyringContract.DATA,
                expiring.sign(
                    ScopedKeyringContract.DATA,
                    ScopedKeyringContract.CREATED.plus(Duration.ofDays(11))
                )
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            "and the key is stored once, still trusted",
            keyring.all().stream().map(ScopedKeyring.ScopedKey::state).collect(Collectors.toList()),
            new IsEqual<>(List.of("trusted"))
        );
    }

    @Test
    public void reofferWithNewSubkeyTrustsIt() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED);
        final TestPgpKeys grown = subkeyed.withNewSubkey();
        MatcherAssert.assertThat(
            "a subkey the pinned copy does not have is unknown",
            keyring.trust(ScopedKeyringContract.SCOPE, grown.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "the copy with a new subkey is the pinned key",
            keyring.offer(ScopedKeyringContract.SCOPE, grown.armored(), "a later request"),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "the new subkey is trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, grown.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a signature of the new subkey verifies",
            verifier.verify(ScopedKeyringContract.DATA, grown.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "and so does one of the subkey pinned first",
            verifier.verify(ScopedKeyringContract.DATA, subkeyed.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    @Test
    public void reofferWithRevocationDisablesKey() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a signature of the pinned key verifies",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        keyring.offer(ScopedKeyringContract.SCOPE, first.revoked().armored(), "a later request");
        MatcherAssert.assertThat(
            "once the key is offered with its revocation, it verifies nothing",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "and is not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, first.keyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        keyring.add(ScopedKeyringContract.SCOPE, first.armored(), "the copy before", "admin");
        MatcherAssert.assertThat(
            "an admin adding the copy without the revocation does not take it back",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    @Test
    public void reofferWithForeignSubkeyNotTrusted() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        final TestPgpKeys foreign = first.withForeignSubkey();
        keyring.offer(ScopedKeyringContract.SCOPE, foreign.armored(), "a later request");
        MatcherAssert.assertThat(
            "a subkey the primary key did not bind is not stored with the pin",
            ScopedKeyringContract.holds(keyring.all().get(0).armored(), foreign.signingKeyId()),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a subkey bound by another primary key is not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, foreign.signingKeyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "its signature is not verified",
            verifier.verify(ScopedKeyringContract.DATA, foreign.sign(ScopedKeyringContract.DATA)),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "while the pinned primary key still verifies",
            verifier.verify(ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    @Test
    public void unusableKeyNeverPins() {
        final ScopedKeyring keyring = this.keyring();
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "a key whose primary key is revoked is not pinned in a scope without a trusted key",
                keyring.offer(
                    ScopedKeyringContract.SCOPE, withdrawn.armored(), ScopedKeyringContract.ASKED
                ),
                new IsEqual<>(ScopedKeyring.Trust.PENDING)
            );
            MatcherAssert.assertThat(
                "nor is a key without a key that signs",
                keyring.offer(
                    ScopedKeyringContract.SCOPE, signless.armored(), ScopedKeyringContract.ASKED
                ),
                new IsEqual<>(ScopedKeyring.Trust.PENDING)
            );
            MatcherAssert.assertThat(
                "each is logged as unusable",
                Collections.frequency(logs.actions(), "pgp_key_unusable"),
                new IsEqual<>(2)
            );
        }
        MatcherAssert.assertThat(
            "both are stored as pending",
            keyring.all().stream().map(ScopedKeyring.ScopedKey::state).collect(Collectors.toList()),
            new IsEqual<>(List.of("pending", "pending"))
        );
        MatcherAssert.assertThat(
            "the scope has no trusted key",
            keyring.trustedKeys(ScopedKeyringContract.SCOPE),
            new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "so the first usable key is pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
    }

    @Test
    public void descriptionStored() {
        final ScopedKeyring keyring = this.keyring();
        keyring.add(ScopedKeyringContract.SCOPE, first.armored(), "release key", "admin");
        keyring.offer(ScopedKeyringContract.SCOPE, second.armored(), ScopedKeyringContract.ASKED);
        final List<ScopedKeyring.ScopedKey> all = keyring.all();
        MatcherAssert.assertThat(
            "a key an admin adds carries its description",
            ScopedKeyringContract.find(all, first.keyIdHex()).description(),
            new IsEqual<>("release key")
        );
        MatcherAssert.assertThat(
            "a key stored on first use has none",
            ScopedKeyringContract.find(all, second.keyIdHex()).description(),
            new IsNull<>()
        );
    }

    @Test
    public void marksListed() {
        final ScopedKeyring keyring = this.keyring();
        final String other = "terraform:registry.example.com/other";
        keyring.unsignedWaiting(ScopedKeyringContract.SCOPE, ScopedKeyringContract.ASKED);
        keyring.setMark(
            "Terraform:Registry.Example.com/Other", ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin"
        );
        List<ScopedKeyring.ScopeMark> marks = keyring.marks();
        MatcherAssert.assertThat(
            "every marked scope is listed, by scope, in lower case",
            marks.stream().map(ScopedKeyring.ScopeMark::scope).collect(Collectors.toList()),
            new IsEqual<>(List.of(ScopedKeyringContract.SCOPE, other))
        );
        MatcherAssert.assertThat(
            "a scope waits for an admin",
            marks.get(0).mark(), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_WAITING)
        );
        MatcherAssert.assertThat(
            "for the request that asked",
            marks.get(0).requestedFor(), new IsEqual<>(ScopedKeyringContract.ASKED)
        );
        MatcherAssert.assertThat(
            "no admin marked it", marks.get(0).markedBy(), new IsNull<>()
        );
        MatcherAssert.assertThat(
            "the other is allowed",
            marks.get(1).mark(), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        MatcherAssert.assertThat(
            "by the admin", marks.get(1).markedBy(), new IsEqual<>("admin")
        );
        MatcherAssert.assertThat(
            "at a time", marks.get(1).markedAt(), new IsNot<>(new IsNull<>())
        );
        keyring.setMark(ScopedKeyringContract.SCOPE, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "root");
        keyring.setMark(other, ScopedKeyring.Mark.NONE, "admin");
        marks = keyring.marks();
        MatcherAssert.assertThat(
            "a scope whose mark is removed is not listed",
            marks.stream().map(ScopedKeyring.ScopeMark::scope).collect(Collectors.toList()),
            new IsEqual<>(List.of(ScopedKeyringContract.SCOPE))
        );
        MatcherAssert.assertThat(
            "an admin allowed the waiting scope",
            marks.get(0).mark(), new IsEqual<>(ScopedKeyring.Mark.UNSIGNED_ALLOWED)
        );
        MatcherAssert.assertThat(
            "it names the admin", marks.get(0).markedBy(), new IsEqual<>("root")
        );
        MatcherAssert.assertThat(
            "and keeps the request that asked",
            marks.get(0).requestedFor(), new IsEqual<>(ScopedKeyringContract.ASKED)
        );
    }

    @Test
    public void strangerBindingDoesNotExtendSubkeyExpiry() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, expiring.armored(), ScopedKeyringContract.ASKED);
        final String pinned = keyring.all().get(0).armored();
        keyring.offer(
            ScopedKeyringContract.SCOPE,
            expiring.withStrangerBinding(Duration.ofDays(50_000)).armored(), "a later request"
        );
        MatcherAssert.assertThat(
            "a binding made by another key is not stored",
            keyring.all().get(0).armored(), new IsEqual<>(pinned)
        );
        MatcherAssert.assertThat(
            "so a signature made after the subkey expired stays refused",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA,
                expiring.sign(
                    ScopedKeyringContract.DATA,
                    ScopedKeyringContract.CREATED.plus(Duration.ofDays(30))
                )
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void reofferWithRenewedPrimaryRefreshesPin() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(
            ScopedKeyringContract.SCOPE, ephemeral.armored(), ScopedKeyringContract.ASKED
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        final byte[] late = ephemeral.sign(
            ScopedKeyringContract.DATA, ScopedKeyringContract.CREATED.plus(Duration.ofDays(2))
        );
        MatcherAssert.assertThat(
            "a signature made after the pinned primary key expired is refused",
            verifier.verify(ScopedKeyringContract.DATA, late),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        keyring.offer(
            ScopedKeyringContract.SCOPE, ephemeral.renewed(Duration.ofDays(10)).armored(),
            "a later request"
        );
        MatcherAssert.assertThat(
            "the primary key's own new certification with a later expiry reaches the pin",
            verifier.verify(ScopedKeyringContract.DATA, late),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    @Test
    public void forgedPrimarySelfCertDoesNotExtendExpiry() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(
            ScopedKeyringContract.SCOPE, ephemeral.armored(), ScopedKeyringContract.ASKED
        );
        final String pinned = keyring.all().get(0).armored();
        keyring.offer(
            ScopedKeyringContract.SCOPE,
            ephemeral.withForgedSelfCertification(Duration.ofDays(50_000)).armored(),
            "a later request"
        );
        MatcherAssert.assertThat(
            "a certification under the primary key's id that it did not make is not stored",
            keyring.all().get(0).armored(), new IsEqual<>(pinned)
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a signature made while the key was valid verifies",
            verifier.verify(
                ScopedKeyringContract.DATA,
                ephemeral.sign(
                    ScopedKeyringContract.DATA, ScopedKeyringContract.CREATED.plusSeconds(3600)
                )
            ),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
        MatcherAssert.assertThat(
            "a signature made after the key expired stays refused",
            verifier.verify(
                ScopedKeyringContract.DATA,
                ephemeral.sign(
                    ScopedKeyringContract.DATA,
                    ScopedKeyringContract.CREATED.plus(Duration.ofDays(2))
                )
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void reofferWithJunkCertificationsLeavesArmorUnchanged() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        final String pinned = keyring.all().get(0).armored();
        MatcherAssert.assertThat(
            "a copy padded with certifications of other keys is still the pinned key",
            keyring.offer(ScopedKeyringContract.SCOPE, first.withJunk(40).armored(), "junk"),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "and adds nothing to it",
            keyring.all().get(0).armored(), new IsEqual<>(pinned)
        );
        keyring.add(ScopedKeyringContract.SCOPE, first.withJunk(40).armored(), "junk", "admin");
        MatcherAssert.assertThat(
            "nor does an admin adding it",
            keyring.all().get(0).armored(), new IsEqual<>(pinned)
        );
    }

    @Test
    public void oversizedArmorRefused() {
        final ScopedKeyring keyring = this.keyring();
        final byte[] key = first.armored();
        final byte[] padded = new byte[key.length + 64 * 1024];
        System.arraycopy(key, 0, padded, 0, key.length);
        java.util.Arrays.fill(padded, key.length, padded.length, (byte) '\n');
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.offer(ScopedKeyringContract.SCOPE, padded, ScopedKeyringContract.ASKED),
            "a key in more than 64 KiB is not offered"
        );
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.add(ScopedKeyringContract.SCOPE, padded, "big", "admin"),
            "nor added"
        );
        MatcherAssert.assertThat("nothing is stored", keyring.all(), new IsEqual<>(List.of()));
    }

    @Test
    public void oversizedRefreshSkipped() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys left = first.withUserIds("left", 80);
        final TestPgpKeys right = first.withUserIds("right", 80);
        MatcherAssert.assertThat(
            "each copy alone fits in 64 KiB",
            left.armored().length <= 64 * 1024 && right.armored().length <= 64 * 1024,
            new IsEqual<>(true)
        );
        keyring.offer(ScopedKeyringContract.SCOPE, left.armored(), ScopedKeyringContract.ASKED);
        final String pinned = keyring.all().get(0).armored();
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            MatcherAssert.assertThat(
                "the other copy is the pinned key",
                keyring.offer(ScopedKeyringContract.SCOPE, right.armored(), "a later request"),
                new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
            );
            MatcherAssert.assertThat(
                "joining both would exceed 64 KiB, which is logged",
                logs.actions(), new IsIterableContaining<>(new IsEqual<>("pgp_key_too_large"))
            );
        }
        MatcherAssert.assertThat(
            "and the stored copy is left as it was",
            keyring.all().get(0).armored(), new IsEqual<>(pinned)
        );
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.add(ScopedKeyringContract.SCOPE, right.armored(), "both", "admin"),
            "an admin cannot add it either"
        );
    }

    @Test
    public void certifyOnlyPrimaryDoesNotVerifyData() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED);
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            "a primary key whose flags say it only certifies verifies no data signature",
            verifier.verify(
                ScopedKeyringContract.DATA, subkeyed.signWithPrimary(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
        MatcherAssert.assertThat(
            "and is not trusted for one",
            keyring.trust(ScopedKeyringContract.SCOPE, subkeyed.keyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        MatcherAssert.assertThat(
            "while its signing subkey verifies",
            verifier.verify(ScopedKeyringContract.DATA, subkeyed.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    @Test
    public void reofferPendingWithNewSubkeyStaysPending() {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        keyring.offer(ScopedKeyringContract.SCOPE, subkeyed.armored(), ScopedKeyringContract.ASKED);
        final TestPgpKeys grown = subkeyed.withNewSubkey();
        MatcherAssert.assertThat(
            "a pending key offered with a new subkey is still pending",
            keyring.offer(ScopedKeyringContract.SCOPE, grown.armored(), "a later request"),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "its new subkey is pending, not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, grown.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and its signature is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, grown.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void concurrentVerificationIsStable() throws Exception {
        final ScopedKeyring keyring = this.keyring();
        keyring.offer(ScopedKeyringContract.SCOPE, expiring.armored(), ScopedKeyringContract.ASKED);
        keyring.add(ScopedKeyringContract.SCOPE, ephemeral.armored(), "expires", "admin");
        ScopedKeyringContract.stable(new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)));
    }

    @Test
    public void primaryWithoutSelfSignatureNeverPins() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys bare = TestPgpKeys.withoutSelfSignature();
        MatcherAssert.assertThat(
            "a primary key that never certified itself verifies nothing, so it is not pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, bare.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.PENDING)
        );
        MatcherAssert.assertThat(
            "and its signature is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, bare.sign(ScopedKeyringContract.DATA)
            ),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
    }

    @Test
    public void oversizedRevokedStoredCopyKeepsRevocation() {
        final ScopedKeyring keyring = this.keyring();
        final TestPgpKeys big = first.withUserIds("big", 300).revoked();
        MatcherAssert.assertThat(
            "the stored copy takes more than 64 KiB",
            big.armored().length > 64 * 1024, new IsEqual<>(true)
        );
        this.store(
            keyring,
            new ScopedKeyring.ScopedKey(
                ScopedKeyringContract.SCOPE, first.keyIdHex(), first.fingerprint(),
                new String(big.armored(), StandardCharsets.US_ASCII), "trusted", null, "admin",
                Instant.now(), null
            )
        );
        final String stored = keyring.all().get(0).armored();
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.add(ScopedKeyringContract.SCOPE, first.armored(), "again", "admin"),
            "an admin cannot replace a stored copy the key cannot be joined with"
        );
        keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
        MatcherAssert.assertThat(
            "the stored copy is kept, revocation included",
            keyring.all().get(0).armored(), new IsEqual<>(stored)
        );
        MatcherAssert.assertThat(
            "so the key verifies nothing",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, first.sign(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    @Test
    public void unreadableStoredCopyIsNotReplaced() {
        final ScopedKeyring keyring = this.keyring();
        final String garbage = "-----BEGIN PGP PUBLIC KEY BLOCK-----\n\nnot a key\n";
        this.store(
            keyring,
            new ScopedKeyring.ScopedKey(
                ScopedKeyringContract.SCOPE, first.keyIdHex(), first.fingerprint(), garbage,
                "trusted", null, "admin", Instant.now(), null
            )
        );
        Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> keyring.add(ScopedKeyringContract.SCOPE, first.armored(), "again", "admin"),
            "an admin cannot replace a stored copy of the key that cannot be read"
        );
        try (Capture logs = Capture.of("com.auto1.pantera.security.pgp")) {
            keyring.offer(ScopedKeyringContract.SCOPE, first.armored(), ScopedKeyringContract.ASKED);
            MatcherAssert.assertThat(
                "an offer does not refresh it, and says so",
                logs.actions(), new IsIterableContaining<>(new IsEqual<>("pgp_key_refresh"))
            );
        }
        MatcherAssert.assertThat(
            "the stored copy is left as it is",
            keyring.all().get(0).armored(), new IsEqual<>(garbage)
        );
    }

    /**
     * Put a stored key into an in-memory keyring as it is, without any
     * check, for the tests of other modules: a row of a shape only the
     * database can hold, such as one added by hand on 2.2.20.
     *
     * @param keyring In-memory keyring
     * @param key Stored key
     */
    public static void storeAsIs(
        final InMemoryScopedKeyring keyring, final ScopedKeyring.ScopedKey key
    ) {
        keyring.store(key);
    }

    /**
     * Store a key the way 2.2.20 operators added one by hand: a trusted
     * {@code maven} row for its primary key and one for its signing subkey,
     * each holding the whole key.
     *
     * @param keyring Keyring from {@link #keyring()}
     * @param key Key with a signing subkey
     */
    private void storedPerKey(final ScopedKeyring keyring, final TestPgpKeys key) {
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(key.keyIdHex(), key.fingerprint(), key.armored())
        );
        this.store(
            keyring,
            ScopedKeyringContract.handAdded(
                TestPgpKeys.hex(key.signingKeyId()), ScopedKeyringContract.OTHER, key.armored()
            )
        );
    }

    /**
     * A trusted {@code maven} row as one added by hand on 2.2.20 is after
     * the upgrade to 2.2.21.
     *
     * @param id Id of the key or subkey the row is keyed by
     * @param fingerprint Fingerprint stored with it
     * @param armored The whole block stored in the row
     * @return Stored key
     */
    private static ScopedKeyring.ScopedKey handAdded(
        final String id, final String fingerprint, final byte[] armored
    ) {
        return new ScopedKeyring.ScopedKey(
            ScopedKeyringContract.MAVEN, id, fingerprint, new String(armored, StandardCharsets.US_ASCII),
            "trusted", null, "admin", Instant.now(), null
        );
    }

    /**
     * Key ids of keys.
     *
     * @param keys Keys
     * @return Their primary key ids
     */
    private static List<String> ids(final List<ScopedKeyring.ScopedKey> keys) {
        return keys.stream().map(ScopedKeyring.ScopedKey::keyIdHex).collect(Collectors.toList());
    }

    /**
     * Verify the same signatures from 16 threads at once through one shared
     * view of the trusted keys: every check of a signature gives the same
     * result.
     *
     * @param verifier Verifier over a shared view that trusts
     *  {@link #expiring} and {@link #ephemeral}
     * @throws Exception On a failure of the threads
     */
    static void stable(final PgpVerifier verifier) throws Exception {
        final Instant valid = ScopedKeyringContract.CREATED.plusSeconds(3600);
        final Instant late = ScopedKeyringContract.CREATED.plus(Duration.ofDays(2));
        final Map<String, byte[]> sigs = Map.of(
            "a subkey signature made while the subkey was valid",
            expiring.sign(ScopedKeyringContract.DATA, valid),
            "a subkey signature made after the subkey expired",
            expiring.sign(ScopedKeyringContract.DATA, late),
            "a primary key signature made while the key was valid",
            ephemeral.sign(ScopedKeyringContract.DATA, valid),
            "a primary key signature made after the key expired",
            ephemeral.sign(ScopedKeyringContract.DATA, late)
        );
        final Map<String, PgpVerifier.Result> expected = Map.of(
            "a subkey signature made while the subkey was valid", PgpVerifier.Result.VERIFIED,
            "a subkey signature made after the subkey expired", PgpVerifier.Result.UNTRUSTED_KEY,
            "a primary key signature made while the key was valid", PgpVerifier.Result.VERIFIED,
            "a primary key signature made after the key expired", PgpVerifier.Result.UNTRUSTED_KEY
        );
        final Map<String, Set<PgpVerifier.Result>> seen = new ConcurrentHashMap<>();
        final CountDownLatch start = new CountDownLatch(1);
        final ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            final List<Future<?>> runs = new ArrayList<>();
            for (int thread = 0; thread < 16; thread += 1) {
                runs.add(
                    pool.submit(
                        () -> {
                            start.await();
                            for (int round = 0; round < 250; round += 1) {
                                for (final Map.Entry<String, byte[]> sig : sigs.entrySet()) {
                                    seen.computeIfAbsent(
                                        sig.getKey(), any -> ConcurrentHashMap.newKeySet()
                                    ).add(verifier.verify(ScopedKeyringContract.DATA, sig.getValue()));
                                }
                            }
                            return null;
                        }
                    )
                );
            }
            start.countDown();
            for (final Future<?> run : runs) {
                run.get(120L, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        for (final Map.Entry<String, PgpVerifier.Result> want : expected.entrySet()) {
            MatcherAssert.assertThat(
                want.getKey() + " always gives one result",
                seen.get(want.getKey()), new IsEqual<>(Set.of(want.getValue()))
            );
        }
    }

    /**
     * A stored key by its id.
     *
     * @param keys Stored keys
     * @param id Primary key id
     * @return The key
     */
    private static ScopedKeyring.ScopedKey find(
        final List<ScopedKeyring.ScopedKey> keys, final String id
    ) {
        return keys.stream().filter(key -> key.keyIdHex().equals(id)).findFirst().orElseThrow();
    }

    /**
     * Whether an armored key holds a key or subkey, fit to sign or not.
     *
     * @param armored ASCII-armored key as stored
     * @param keyId Id of the key or subkey
     * @return Whether the key holds it
     */
    private static boolean holds(final String armored, final long keyId) {
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(armored.getBytes(StandardCharsets.US_ASCII))
        )) {
            final Iterator<PGPPublicKeyRing> rings =
                new BcPGPPublicKeyRingCollection(decoder).getKeyRings();
            boolean res = false;
            while (!res && rings.hasNext()) {
                res = rings.next().getPublicKey(keyId) != null;
            }
            return res;
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * How many revocations of its primary key a stored key carries that a
     * key made.
     *
     * @param armored ASCII-armored key as stored
     * @param issuer Id of the key that made them
     * @return Count
     */
    private static int revocationsBy(final String armored, final long issuer) {
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(armored.getBytes(StandardCharsets.US_ASCII))
        )) {
            int res = 0;
            final Iterator<PGPPublicKeyRing> rings =
                new BcPGPPublicKeyRingCollection(decoder).getKeyRings();
            while (rings.hasNext()) {
                final Iterator<PGPSignature> sigs = rings.next().getPublicKey()
                    .getSignaturesOfType(PGPSignature.KEY_REVOCATION);
                while (sigs.hasNext()) {
                    if (sigs.next().getKeyID() == issuer) {
                        res += 1;
                    }
                }
            }
            return res;
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A stored key of the scope in a state, as offered on first use.
     *
     * @param key Key
     * @param state State
     * @return Stored key
     */
    private static ScopedKeyring.ScopedKey row(final TestPgpKeys key, final String state) {
        return new ScopedKeyring.ScopedKey(
            ScopedKeyringContract.SCOPE, key.keyIdHex(), key.fingerprint(),
            new String(key.armored(), StandardCharsets.US_ASCII), state,
            ScopedKeyringContract.ASKED, "first-use", Instant.now(), null
        );
    }

    /**
     * The user ids of a stored key that carry a revocation, made by anyone.
     *
     * @param armored ASCII-armored key as stored
     * @return User ids, in the order of the key
     */
    private static List<String> revokedUserIds(final String armored) {
        try (InputStream decoder = PGPUtil.getDecoderStream(
            new ByteArrayInputStream(armored.getBytes(StandardCharsets.US_ASCII))
        )) {
            final List<String> res = new ArrayList<>();
            final Iterator<PGPPublicKeyRing> rings =
                new BcPGPPublicKeyRingCollection(decoder).getKeyRings();
            while (rings.hasNext()) {
                final org.bouncycastle.openpgp.PGPPublicKey primary = rings.next().getPublicKey();
                final Iterator<String> users = primary.getUserIDs();
                while (users.hasNext()) {
                    final String user = users.next();
                    final Iterator<PGPSignature> sigs = primary.getSignaturesForID(user);
                    boolean revoked = false;
                    while (sigs != null && sigs.hasNext()) {
                        revoked = revoked || sigs.next().getSignatureType()
                            == PGPSignature.CERTIFICATION_REVOCATION;
                    }
                    if (revoked) {
                        res.add(user);
                    }
                }
            }
            return res;
        } catch (final IOException err) {
            throw new UncheckedIOException(err);
        } catch (final PGPException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * A pinned key whose subkey is unfit to sign: the primary key is
     * trusted, the subkey and its signatures are not.
     *
     * @param keyring Empty keyring
     * @param key Key whose subkey signs
     */
    private static void unfitSubkey(final ScopedKeyring keyring, final TestPgpKeys key) {
        MatcherAssert.assertThat(
            "the key is pinned",
            keyring.offer(ScopedKeyringContract.SCOPE, key.armored(), ScopedKeyringContract.ASKED),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "its primary key is trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, key.keyId()),
            new IsEqual<>(ScopedKeyring.Trust.TRUSTED)
        );
        MatcherAssert.assertThat(
            "its subkey is not",
            keyring.trust(ScopedKeyringContract.SCOPE, key.signingKeyId()),
            new IsNot<>(new IsEqual<>(ScopedKeyring.Trust.TRUSTED))
        );
        MatcherAssert.assertThat(
            "the view does not hand out the subkey",
            keyring.trusted(ScopedKeyringContract.SCOPE).findByKeyId(key.signingKeyId())
                .isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and a signature of the subkey is not verified",
            new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE)).verify(
                ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)
            ),
            new IsNot<>(new IsEqual<>(PgpVerifier.Result.VERIFIED))
        );
    }

    /**
     * A key that binds another key's signing subkey without a back-signature
     * the subkey made for it: the subkey and its signatures are not trusted,
     * the key's own primary key is.
     *
     * @param keyring Keyring that trusts the key
     * @param key Key that binds the subkey
     * @param other Key whose subkey it is
     * @param how What the binding carries
     */
    private static void subkeyOfAnotherKey(
        final ScopedKeyring keyring, final TestPgpKeys key, final TestPgpKeys other,
        final String how
    ) {
        MatcherAssert.assertThat(
            how + ": the subkey is not trusted",
            keyring.trust(ScopedKeyringContract.SCOPE, other.signingKeyId()),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        final PgpVerifier verifier = new PgpVerifier(keyring.trusted(ScopedKeyringContract.SCOPE));
        MatcherAssert.assertThat(
            how + ": a signature of the subkey is not verified",
            verifier.verify(ScopedKeyringContract.DATA, other.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.UNTRUSTED_KEY)
        );
        MatcherAssert.assertThat(
            how + ": the key's own primary key verifies",
            verifier.verify(ScopedKeyringContract.DATA, key.sign(ScopedKeyringContract.DATA)),
            new IsEqual<>(PgpVerifier.Result.VERIFIED)
        );
    }

    /**
     * Appender keeping the records of a logger.
     */
    private static final class Capture extends AbstractAppender implements AutoCloseable {

        /**
         * Records seen.
         */
        private final List<Record> seen = Collections.synchronizedList(new ArrayList<>());

        /**
         * Logger.
         */
        private final Logger logger;

        /**
         * Ctor.
         *
         * @param logger Logger
         */
        private Capture(final Logger logger) {
            super("ScopedKeyringContract", null, null, true, Property.EMPTY_ARRAY);
            this.logger = logger;
        }

        /**
         * Capture the records of a logger.
         *
         * @param name Logger name
         * @return Capture
         */
        static Capture of(final String name) {
            final Capture capture = new Capture((Logger) LogManager.getLogger(name));
            capture.start();
            capture.logger.addAppender(capture);
            capture.logger.setLevel(Level.DEBUG);
            return capture;
        }

        /**
         * Actions logged so far.
         *
         * @return Actions
         */
        List<String> actions() {
            return this.records().stream().map(Record::action).collect(Collectors.toList());
        }

        /**
         * Reasons logged so far, of the records that state one.
         *
         * @return Reasons
         */
        List<String> reasons() {
            return this.records().stream().map(Record::reason)
                .filter(reason -> !"null".equals(reason)).collect(Collectors.toList());
        }

        /**
         * Records logged so far.
         *
         * @return Records
         */
        List<Record> records() {
            synchronized (this.seen) {
                return new ArrayList<>(this.seen);
            }
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getMessage() instanceof MapMessage<?, ?> map) {
                this.seen.add(
                    new Record(
                        event.getLevel(),
                        String.valueOf(map.getData().get("event.action")),
                        String.valueOf(map.getData().get("event.reason")),
                        String.valueOf(map.getData().get("message"))
                    )
                );
            }
        }

        /**
         * One record.
         *
         * @param level Level
         * @param action Its {@code event.action}
         * @param reason Its {@code event.reason}, {@code "null"} when none
         * @param message Its message
         */
        record Record(Level level, String action, String reason, String message) {
        }

        @Override
        public void close() {
            this.logger.removeAppender(this);
            this.stop();
        }
    }
}
