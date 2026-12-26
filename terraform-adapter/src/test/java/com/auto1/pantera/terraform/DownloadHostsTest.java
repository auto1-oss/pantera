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

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.client.ClientSlices;
import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link DownloadHosts}.
 *
 * @since 2.2.21
 */
final class DownloadHostsTest {

    /**
     * Registry of the tests.
     */
    private static final URI HTTPS = URI.create("https://registry.example.com");

    @ParameterizedTest
    @ValueSource(strings = {
        "https://releases.example.com/demo/1.0.0/SHA256SUMS",
        "https://RELEASES.example.com/x",
        "https://releases.example.com:8443/x"
    })
    void allowedHost(final String url) {
        MatcherAssert.assertThat(
            DownloadHostsTest.hosts(new FakeHosts(), HTTPS).allowed(URI.create(url)),
            new IsEqual<>(true)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://releases.example.com/x",
        "https://evil.example.net/x",
        "https://releases.example.com.evil.example.net/x",
        "https://user@releases.example.com/x",
        "ftp://releases.example.com/x",
        "file:///etc/passwd",
        "/relative/path"
    })
    void refusedUrl(final String url) {
        MatcherAssert.assertThat(
            DownloadHostsTest.hosts(new FakeHosts(), HTTPS).allowed(URI.create(url)),
            new IsEqual<>(false)
        );
    }

    @Test
    void httpOnlyForHttpRegistry() {
        MatcherAssert.assertThat(
            DownloadHostsTest.hosts(new FakeHosts(), URI.create("http://registry.example.com"))
                .allowed(URI.create("http://releases.example.com/x")),
            new IsEqual<>(true)
        );
    }

    @Test
    void emptyAllowlistAllowsNothing() {
        MatcherAssert.assertThat(
            new DownloadHosts(new FakeHosts(), Set.of(), HTTPS)
                .allowed(URI.create("https://releases.example.com/x")),
            new IsEqual<>(false)
        );
    }

    @Test
    void redirectToAllowedHostFollowed() throws Exception {
        final FakeHosts fake = new FakeHosts()
            .serve(
                "releases.example.com",
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.from(RsStatus.MOVED_TEMPORARILY)
                        .header("Location", "https://objects.example.com/blob?sig=a%2Fb").build()
                )
            )
            .serve(
                "objects.example.com",
                (line, headers, body) -> CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body("sums".getBytes()).build()
                )
            );
        final Response res = DownloadHostsTest.hosts(fake, HTTPS)
            .get(URI.create("https://releases.example.com/demo/SHA256SUMS")).get();
        MatcherAssert.assertThat("final answer", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "both hops asked, the query kept as sent",
            fake.asked(),
            new IsEqual<>(
                List.of(
                    "https://releases.example.com/demo/SHA256SUMS",
                    "https://objects.example.com/blob?sig=a%2Fb"
                )
            )
        );
        for (final Headers sent : fake.sent()) {
            MatcherAssert.assertThat(
                "every hop asks the client not to follow redirects itself",
                sent.values(ClientSlices.NO_REDIRECTS).isEmpty(), new IsEqual<>(false)
            );
        }
    }

    @Test
    void redirectToForeignHostRefused() {
        final FakeHosts fake = new FakeHosts().serve(
            "releases.example.com",
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.temporaryRedirect()
                    .header("Location", "https://evil.example.net/sums").build()
            )
        );
        final CompletionException err = Assertions.assertThrows(
            CompletionException.class,
            () -> DownloadHostsTest.hosts(fake, HTTPS)
                .get(URI.create("https://releases.example.com/sums")).join()
        );
        MatcherAssert.assertThat(
            "refused", err.getCause(), new IsInstanceOf(DownloadHosts.NotAllowed.class)
        );
        MatcherAssert.assertThat(
            "the foreign host is never asked",
            fake.asked(), new IsEqual<>(List.of("https://releases.example.com/sums"))
        );
    }

    @Test
    void tooManyRedirectsRefused() {
        final FakeHosts fake = new FakeHosts().serve(
            "releases.example.com",
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.from(RsStatus.MOVED_TEMPORARILY)
                    .header("Location", line.uri().getPath() + "x").build()
            )
        );
        final CompletionException err = Assertions.assertThrows(
            CompletionException.class,
            () -> DownloadHostsTest.hosts(fake, HTTPS)
                .get(URI.create("https://releases.example.com/a")).join()
        );
        MatcherAssert.assertThat(
            "refused", err.getCause(), new IsInstanceOf(DownloadHosts.NotAllowed.class)
        );
        MatcherAssert.assertThat(
            "the first request and five redirects",
            fake.asked().size(), new IsEqual<>(DownloadHosts.MAX_HOPS + 1)
        );
    }

    @Test
    void notAllowedUrlNeverAsked() {
        final FakeHosts fake = new FakeHosts();
        Assertions.assertThrows(
            CompletionException.class,
            () -> DownloadHostsTest.hosts(fake, HTTPS)
                .get(URI.create("https://evil.example.net/sums")).join()
        );
        MatcherAssert.assertThat("nothing asked", fake.asked().isEmpty(), new IsEqual<>(true));
    }

    private static DownloadHosts hosts(final FakeHosts fake, final URI registry) {
        return new DownloadHosts(
            fake, Set.of("releases.example.com", "objects.example.com"), registry
        );
    }
}
