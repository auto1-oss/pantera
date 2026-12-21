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

import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ProviderShasums#blockedStored} while the registry fails: a
 * failed lookup of the registry's date is not repeated for a minute.
 *
 * @since 2.2.21
 */
final class ProviderShasumsStoredDateTest {

    /**
     * Start.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    @Test
    void failedDateLookupIsNotRepeatedForAMinute() throws Exception {
        final AtomicReference<Instant> now = new AtomicReference<>(ProviderShasumsStoredDateTest.NOW);
        final FakeHosts hosts = new FakeHosts();
        hosts.serve(
            "registry.example.com",
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.internalError().build()
            )
        );
        final Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        final URI registry = URI.create("https://registry.example.com");
        final ProviderShasums shasums = new ProviderShasums(
            new RegistryClient(hosts.https("registry.example.com"), clock, registry),
            new DownloadHosts(hosts, Set.of("releases.example.com"), registry),
            new InMemoryStorage(), new ProviderTrust(new WatchedKeyring()),
            new ProviderDownloadSliceTest.Cool(), () -> Duration.ofDays(7), "tf",
            "registry.example.com", clock, Runnable::run
        );
        MatcherAssert.assertThat(
            "served", shasums.blockedStored("example", "demo", "1.0.0", new Headers()).get()
                .isPresent(), new IsEqual<>(false)
        );
        now.set(ProviderShasumsStoredDateTest.NOW.plusSeconds(30L));
        shasums.blockedStored("example", "demo", "1.0.0", new Headers()).get();
        MatcherAssert.assertThat("one call", hosts.asked().size(), new IsEqual<>(1));
        now.set(ProviderShasumsStoredDateTest.NOW.plusSeconds(61L));
        shasums.blockedStored("example", "demo", "1.0.0", new Headers()).get();
        MatcherAssert.assertThat("asked again", hosts.asked().size(), new IsEqual<>(2));
    }
}
