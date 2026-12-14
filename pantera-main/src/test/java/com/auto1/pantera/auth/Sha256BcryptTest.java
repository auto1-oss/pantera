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
package com.auto1.pantera.auth;

import org.apache.commons.codec.digest.DigestUtils;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.mindrot.jbcrypt.BCrypt;

/**
 * Tests for {@link Sha256Bcrypt} and the stored forms
 * {@link AuthFromDb#accepts(String, String)} takes.
 */
final class Sha256BcryptTest {

    /**
     * Password of the user.
     */
    private static final String PASS = "Bob-Secret-1";

    /**
     * Its digest, as a {@code security/users} file of type sha256 holds it.
     */
    private static final String DIGEST = DigestUtils.sha256Hex(Sha256BcryptTest.PASS);

    @Test
    void storedDigestAcceptsThePassword() {
        MatcherAssert.assertThat(
            AuthFromDb.accepts(Sha256Bcrypt.of(Sha256BcryptTest.DIGEST), Sha256BcryptTest.PASS),
            new IsEqual<>(true)
        );
    }

    @Test
    void storedDigestDoesNotAcceptTheDigest() {
        MatcherAssert.assertThat(
            AuthFromDb.accepts(Sha256Bcrypt.of(Sha256BcryptTest.DIGEST), Sha256BcryptTest.DIGEST),
            new IsEqual<>(false)
        );
    }

    @Test
    void storedDigestHoldsTheDigestAndNotAnother() {
        final String stored = Sha256Bcrypt.of(Sha256BcryptTest.DIGEST);
        MatcherAssert.assertThat(
            "it holds the digest it was made of",
            Sha256Bcrypt.holds(stored, Sha256BcryptTest.DIGEST), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and no other",
            Sha256Bcrypt.holds(stored, DigestUtils.sha256Hex("Other-Secret-1")),
            new IsEqual<>(false)
        );
    }

    @Test
    void bcryptOfTheDigestWithoutTheMarkIsNotThisForm() {
        final String bcrypt = BCrypt.hashpw(Sha256BcryptTest.DIGEST, BCrypt.gensalt());
        MatcherAssert.assertThat(
            "not this form",
            Sha256Bcrypt.is(bcrypt), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "so the password does not sign in with it",
            AuthFromDb.accepts(bcrypt, Sha256BcryptTest.PASS), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "marked, it does",
            AuthFromDb.accepts(Sha256Bcrypt.marked(bcrypt), Sha256BcryptTest.PASS),
            new IsEqual<>(true)
        );
    }

    @Test
    void bcryptOfThePasswordIsNotThisForm() {
        final String bcrypt = BCrypt.hashpw(Sha256BcryptTest.PASS, BCrypt.gensalt());
        MatcherAssert.assertThat(
            "not this form",
            Sha256Bcrypt.is(bcrypt), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and it accepts the password as before",
            AuthFromDb.accepts(bcrypt, Sha256BcryptTest.PASS), new IsEqual<>(true)
        );
    }

    @Test
    void bareDigestAcceptsThePassword() {
        MatcherAssert.assertThat(
            AuthFromDb.accepts(Sha256BcryptTest.DIGEST, Sha256BcryptTest.PASS),
            new IsEqual<>(true)
        );
    }
}
