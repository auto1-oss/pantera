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
package com.auto1.pantera.http.log;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ClientAddress}.
 */
final class ClientAddressTest {

    @AfterEach
    void restore() {
        ClientBaseUrlSettingsRegistry.uninstall();
    }

    @Test
    void proxyProtocolIgnoresForwardedFor() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(ClientAddressTest.xff("203.0.113.9, 10.0.0.2"), "198.51.100.7", true),
            new IsEqual<>("198.51.100.7")
        );
    }

    @Test
    void untrustedIgnoresForwardedFor() {
        ClientAddressTest.trust(false);
        MatcherAssert.assertThat(
            ClientAddress.of(ClientAddressTest.xff("203.0.113.9"), "10.0.0.2", false),
            new IsEqual<>("10.0.0.2")
        );
    }

    @Test
    void trustedTakesRightMostEntry() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(
                ClientAddressTest.xff("203.0.113.9, 198.51.100.7"), "10.0.0.2", false
            ),
            new IsEqual<>("198.51.100.7")
        );
    }

    @Test
    void trustedIgnoresEmptyEntries() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(ClientAddressTest.xff("203.0.113.9, 198.51.100.7, ,"), "10.0.0.2", false),
            new IsEqual<>("198.51.100.7")
        );
    }

    @Test
    void trustedFallsBackToRealIpThenPeer() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            "X-Real-IP when there is no X-Forwarded-For",
            ClientAddress.of(new Headers().add("X-Real-IP", " 192.0.2.4 "), "10.0.0.2", false),
            new IsEqual<>("192.0.2.4")
        );
        MatcherAssert.assertThat(
            "the peer when neither header is there",
            ClientAddress.of(Headers.EMPTY, "10.0.0.2", false),
            new IsEqual<>("10.0.0.2")
        );
    }

    @Test
    void unknownPeerIsNull() {
        ClientAddressTest.trust(false);
        MatcherAssert.assertThat(
            ClientAddress.of(Headers.EMPTY, "unknown", false), new IsNull<>()
        );
    }

    @Test
    void blankPeerIsNull() {
        ClientAddressTest.trust(false);
        MatcherAssert.assertThat(
            ClientAddress.of(Headers.EMPTY, "  ", false), new IsNull<>()
        );
    }

    @Test
    void trustedTakesIpv6RightMostEntry() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(ClientAddressTest.xff("203.0.113.9, 2001:db8::1"), "10.0.0.2", false),
            new IsEqual<>("2001:db8::1")
        );
    }

    @Test
    void trustedSingleEntryWithoutComma() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(ClientAddressTest.xff("203.0.113.9"), "10.0.0.2", false),
            new IsEqual<>("203.0.113.9")
        );
    }

    @Test
    void trustedLastHeaderLineWins() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(
                new Headers().add("X-Forwarded-For", "1.1.1.1, 2.2.2.2")
                    .add("X-Forwarded-For", "3.3.3.3, 198.51.100.7"),
                "10.0.0.2", false
            ),
            new IsEqual<>("198.51.100.7")
        );
    }

    @Test
    void proxyProtocolIgnoresRealIp() {
        ClientAddressTest.trust(true);
        MatcherAssert.assertThat(
            ClientAddress.of(new Headers().add("X-Real-IP", "203.0.113.9"), "198.51.100.7", true),
            new IsEqual<>("198.51.100.7")
        );
    }

    private static Headers xff(final String value) {
        return new Headers().add("X-Forwarded-For", value);
    }

    private static void trust(final boolean on) {
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(on, List.of(), "", "auto")
        );
    }
}
