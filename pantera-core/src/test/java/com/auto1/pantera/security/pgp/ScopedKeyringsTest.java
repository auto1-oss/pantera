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

import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsSame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ScopedKeyrings}.
 *
 * @since 2.2.21
 */
final class ScopedKeyringsTest {

    /**
     * Scope of the tests.
     */
    private static final String SCOPE = "terraform:registry.example.com/example";

    @AfterEach
    void uninstall() {
        ScopedKeyrings.uninstall();
    }

    @Test
    void failsClosedBeforeInstall() {
        ScopedKeyrings.uninstall();
        final ScopedKeyring keyring = ScopedKeyrings.active();
        final byte[] key = TestPgpKeys.generate("early@example.com").armored();
        MatcherAssert.assertThat(
            "no key is trusted",
            keyring.trust(ScopedKeyringsTest.SCOPE, 42L),
            new IsEqual<>(ScopedKeyring.Trust.UNKNOWN)
        );
        MatcherAssert.assertThat(
            "the view verifies nothing",
            keyring.trusted(ScopedKeyringsTest.SCOPE).findByKeyId(42L).isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a scope has no trusted keys",
            keyring.trustedKeys(ScopedKeyringsTest.SCOPE),
            new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "a signature is expected",
            keyring.mark(ScopedKeyringsTest.SCOPE),
            new IsEqual<>(ScopedKeyring.Mark.NONE)
        );
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> keyring.offer(ScopedKeyringsTest.SCOPE, key, "early"),
            "no key is pinned on first use"
        );
        Assertions.assertThrows(
            IllegalStateException.class,
            () -> keyring.add(ScopedKeyringsTest.SCOPE, key, "early", "admin"),
            "nor added"
        );
        MatcherAssert.assertThat(
            "and nothing was stored",
            keyring.all(),
            new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "no scope is marked",
            keyring.marks(),
            new IsEqual<>(List.of())
        );
    }

    @Test
    void installedKeyringIsActive() {
        final ScopedKeyring keyring = new InMemoryScopedKeyring();
        ScopedKeyrings.install(keyring);
        MatcherAssert.assertThat(ScopedKeyrings.active(), new IsSame<>(keyring));
    }
}
