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
package com.auto1.pantera.jetty.http3;

import org.eclipse.jetty.util.Jetty;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * {@link QuicConnector} replicates code of the Jetty release it was written against
 * and works around that release's binding to quiche: a Jetty upgrade must check it
 * again.
 *
 * @since 2.2.21
 */
final class QuicConnectorJettyVersionTest {

    @Test
    void jettyIsTheReleaseQuicConnectorMirrors() {
        MatcherAssert.assertThat(
            "re-verify QuicConnector against the new Jetty (newConnection,"
                + " newServerQuicheSession, ServerQuicheSession.feed and the four stall"
                + " workarounds of the HTTP/3 listener), then update this version",
            Jetty.VERSION, Matchers.equalTo("12.1.16")
        );
    }
}
