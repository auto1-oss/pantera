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
package com.auto1.pantera.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A repository on its own port links to the origin it is served on: the
 * main port's canonical base URL does not serve it.
 *
 * @since 2.2.21
 */
final class DedicatedPortBaseSliceTest {

    /**
     * Canonical base URL of the main port.
     */
    private static final String CANONICAL = "https://registry.example.com";

    @AfterEach
    void tearDown() {
        ClientBaseUrlSettingsRegistry.uninstall();
    }

    @Test
    void stampsTheHostItIsServedOnNotTheCanonicalBase() {
        DedicatedPortBaseSliceTest.settings(false, List.of(), "auto");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(Optional.empty(), Headers.from("Host", "pantera:8081")),
            new IsEqual<>(Optional.of("http://pantera:8081/my-repo"))
        );
    }

    @Test
    void anHttp3RequestIsLinkedWithHttps() {
        DedicatedPortBaseSliceTest.settings(true, List.of(), "auto");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(
                Optional.empty(),
                Headers.from("Host", "pantera:8443")
                    .add(ClientBaseUrl.TRANSPORT, ClientBaseUrl.HTTP3)
                    .add("X-Forwarded-Host", "evil.example.com")
            ),
            new IsEqual<>(Optional.of("https://pantera:8443/my-repo"))
        );
    }

    @Test
    void aForcedSchemeApplies() {
        DedicatedPortBaseSliceTest.settings(false, List.of(), "https");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(Optional.empty(), Headers.from("Host", "pantera:8081")),
            new IsEqual<>(Optional.of("https://pantera:8081/my-repo"))
        );
    }

    @Test
    void trustedForwardedHeadersApply() {
        DedicatedPortBaseSliceTest.settings(true, List.of(), "auto");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(
                Optional.empty(),
                Headers.from("Host", "pantera:8081")
                    .add("X-Forwarded-Proto", "https")
                    .add("X-Forwarded-Host", "npm.example.com")
                    .add("X-Forwarded-Prefix", "/edge")
            ),
            new IsEqual<>(Optional.of("https://npm.example.com/edge/my-repo"))
        );
    }

    @Test
    void untrustedForwardedHeadersDoNot() {
        DedicatedPortBaseSliceTest.settings(false, List.of(), "auto");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(
                Optional.empty(),
                Headers.from("Host", "pantera:8081")
                    .add("X-Forwarded-Proto", "https")
                    .add("X-Forwarded-Host", "evil.example.com")
            ),
            new IsEqual<>(Optional.of("http://pantera:8081/my-repo"))
        );
    }

    @Test
    void aConfiguredUrlStillWins() {
        DedicatedPortBaseSliceTest.settings(false, List.of(), "auto");
        MatcherAssert.assertThat(
            DedicatedPortBaseSliceTest.stamped(
                Optional.of("https://npm.example.com/registry"),
                Headers.from("Host", "pantera:8081")
            ),
            new IsEqual<>(Optional.of("https://npm.example.com/registry"))
        );
    }

    /**
     * Install the client base settings, with the canonical base URL set.
     *
     * @param trust Whether forwarded headers are trusted
     * @param allowlist Host allowlist
     * @param scheme Client base scheme
     */
    private static void settings(
        final boolean trust, final List<String> allowlist, final String scheme
    ) {
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(
                trust, allowlist, DedicatedPortBaseSliceTest.CANONICAL, scheme
            )
        );
    }

    /**
     * The base the slice stamps for {@code GET /my-repo/pkg}.
     *
     * @param configured Configured url, if any
     * @param headers Request headers
     * @return Stamped base
     */
    private static Optional<String> stamped(
        final Optional<String> configured, final Headers headers
    ) {
        final AtomicReference<Optional<String>> seen = new AtomicReference<>(Optional.empty());
        new DedicatedPortBaseSlice(
            (line, hdrs, body) -> {
                seen.set(new ClientBaseUrl(hdrs).stamped());
                return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
            },
            configured
        ).response(new RequestLine(RqMethod.GET, "/my-repo/pkg"), headers, Content.EMPTY).join();
        return seen.get();
    }
}
