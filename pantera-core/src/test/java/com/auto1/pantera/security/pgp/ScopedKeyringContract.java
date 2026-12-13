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

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.message.MapMessage;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsIterableContaining;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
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
            keyring.drop(ScopedKeyringContract.SCOPE, first.keyIdHex(), "admin"),
            new IsEqual<>(true)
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
            keyring.drop(ScopedKeyringContract.SCOPE, first.keyIdHex(), "admin"),
            new IsEqual<>(false)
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
            keyring.drop("TERRAFORM:REGISTRY.EXAMPLE.COM/HASHICORP", first.keyIdHex(), "admin"),
            new IsEqual<>(true)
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
                "trusted", null, "admin", Instant.now()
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
     * Key ids of keys.
     *
     * @param keys Keys
     * @return Their primary key ids
     */
    private static List<String> ids(final List<ScopedKeyring.ScopedKey> keys) {
        return keys.stream().map(ScopedKeyring.ScopedKey::keyIdHex).collect(Collectors.toList());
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
     * Appender keeping the {@code event.action} of the records of a logger.
     */
    private static final class Capture extends AbstractAppender implements AutoCloseable {

        /**
         * Actions of the records.
         */
        private final List<String> seen = Collections.synchronizedList(new ArrayList<>());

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
            synchronized (this.seen) {
                return new ArrayList<>(this.seen);
            }
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getMessage() instanceof MapMessage<?, ?> map) {
                this.seen.add(String.valueOf(map.getData().get("event.action")));
            }
        }

        @Override
        public void close() {
            this.logger.removeAppender(this);
            this.stop();
        }
    }
}
