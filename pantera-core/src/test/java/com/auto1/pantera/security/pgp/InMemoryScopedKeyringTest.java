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

import com.auto1.pantera.http.log.LogCapture;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringStartsWith;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link InMemoryScopedKeyring}.
 *
 * @since 2.2.21
 */
final class InMemoryScopedKeyringTest extends ScopedKeyringContract {

    @Override
    protected ScopedKeyring keyring() {
        return new InMemoryScopedKeyring();
    }

    @Override
    protected void store(final ScopedKeyring keyring, final ScopedKeyring.ScopedKey key) {
        ((InMemoryScopedKeyring) keyring).store(key);
    }

    @Test
    void rowNotKeyedByUpperCaseHexIsLoggedAsSuch() {
        final TestPgpKeys key = TestPgpKeys.generate("lower@example.com");
        final InMemoryScopedKeyring keyring = new InMemoryScopedKeyring();
        keyring.store(
            new ScopedKeyring.ScopedKey(
                "maven", key.keyIdHex().toLowerCase(Locale.ROOT), key.fingerprint(),
                new String(key.armored(), StandardCharsets.US_ASCII), "trusted", null, "admin",
                Instant.now(), null
            )
        );
        try (LogCapture capture = LogCapture.of("com.auto1.pantera.security.pgp")) {
            keyring.trust("maven", key.keyId());
            final List<Map<String, Object>> logged = capture.action("pgp_key_read");
            MatcherAssert.assertThat("the row is logged once", logged.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "as a row whose id is not spelled as a key id",
                String.valueOf(logged.get(0).get("message")),
                new StringStartsWith(
                    "Stored PGP key row is not keyed by 16 upper-case hex digits"
                )
            );
        }
    }
}
