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
package com.auto1.pantera;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.settings.MetricsContext;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The HTTP/3 entry slice records the QUIC connection's address only; forwarded headers are never read.
 */
final class VertxMainHttp3EntryTest {

    @AfterEach
    void restore() {
        ClientBaseUrlSettingsRegistry.uninstall();
    }

    @Test
    void trustedForwardedForIsIgnored() {
        VertxMainHttp3EntryTest.trust(true);
        MatcherAssert.assertThat(
            VertxMainHttp3EntryTest.clientIp(
                "10.0.0.2", new Headers().add("X-Forwarded-For", "203.0.113.9, 198.51.100.7")
            ),
            new IsEqual<>("10.0.0.2")
        );
    }

    @Test
    void untrustedHeadersGivePeer() {
        VertxMainHttp3EntryTest.trust(false);
        MatcherAssert.assertThat(
            VertxMainHttp3EntryTest.clientIp(
                "10.0.0.2", new Headers().add("X-Forwarded-For", "203.0.113.9")
            ),
            new IsEqual<>("10.0.0.2")
        );
    }

    @Test
    void trustedRealIpIsIgnored() {
        VertxMainHttp3EntryTest.trust(true);
        MatcherAssert.assertThat(
            VertxMainHttp3EntryTest.clientIp(
                "10.0.0.2", new Headers().add("X-Real-IP", "192.0.2.4")
            ),
            new IsEqual<>("10.0.0.2")
        );
    }

    @Test
    void trustedWithoutHeadersGivesPeer() {
        VertxMainHttp3EntryTest.trust(true);
        MatcherAssert.assertThat(
            VertxMainHttp3EntryTest.clientIp("10.0.0.2", new Headers()),
            new IsEqual<>("10.0.0.2")
        );
    }

    private static String clientIp(final String peer, final Headers headers) {
        final AtomicReference<String> seen = new AtomicReference<>();
        VertxMain.http3Entry(
            new MetricsContext(Yaml.createYamlMappingBuilder().build()),
            new Slice() {
                @Override
                public CompletableFuture<Response> response(
                    final RequestLine line, final Headers hdrs, final Content body
                ) {
                    seen.set(
                        hdrs.values(EcsLoggingSlice.CTX_CLIENT_IP_HEADER).stream()
                            .findFirst().orElse(null)
                    );
                    return ResponseBuilder.ok().completedFuture();
                }
            },
            peer,
            null
        ).response(RequestLine.from("GET /x HTTP/3"), headers, Content.EMPTY).join();
        return seen.get();
    }

    private static void trust(final boolean on) {
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(on, List.of(), "", "auto")
        );
    }
}
