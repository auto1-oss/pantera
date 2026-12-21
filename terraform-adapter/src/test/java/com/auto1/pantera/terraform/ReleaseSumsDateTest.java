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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.headers.LastModified;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ReleaseSums#storedRelease}: the date of a stored
 * {@code SHA256SUMS} is asked of the release host with a HEAD, once at a
 * time, and a failure or a missing date is not asked again for a minute.
 *
 * @since 2.2.21
 */
final class ReleaseSumsDateTest {

    /**
     * Path of the sums.
     */
    private static final String PATH =
        "/releases/terraform/1.6.6/terraform_1.6.6_SHA256SUMS";

    /**
     * Start.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    @Test
    void dateIsAskedWithAHeadAndRemembered() throws Exception {
        final Rig rig = new Rig();
        final Instant date = ReleaseSumsDateTest.NOW.minus(Duration.ofDays(2));
        rig.answer.set(() -> ResponseBuilder.ok().header(new LastModified(date)).build());
        MatcherAssert.assertThat(
            "the date", rig.date(), new IsEqual<>(Optional.of(date))
        );
        MatcherAssert.assertThat(
            "again", rig.date(), new IsEqual<>(Optional.of(date))
        );
        MatcherAssert.assertThat(
            "one HEAD and no body fetched", rig.hosts.methods(), new IsEqual<>(List.of("HEAD"))
        );
    }

    @Test
    void failureIsNotAskedAgainForAMinute() throws Exception {
        final Rig rig = new Rig();
        rig.answer.set(() -> ResponseBuilder.internalError().build());
        MatcherAssert.assertThat("no date", rig.date(), new IsEqual<>(Optional.empty()));
        rig.now.set(ReleaseSumsDateTest.NOW.plusSeconds(30L));
        rig.date();
        MatcherAssert.assertThat("one call", rig.hosts.asked().size(), new IsEqual<>(1));
        rig.now.set(ReleaseSumsDateTest.NOW.plusSeconds(61L));
        rig.date();
        MatcherAssert.assertThat("asked again", rig.hosts.asked().size(), new IsEqual<>(2));
    }

    @Test
    void replyWithoutADateIsNotAskedAgainForAMinute() throws Exception {
        final Rig rig = new Rig();
        MatcherAssert.assertThat("no date", rig.date(), new IsEqual<>(Optional.empty()));
        rig.date();
        MatcherAssert.assertThat("one call", rig.hosts.asked().size(), new IsEqual<>(1));
        rig.now.set(ReleaseSumsDateTest.NOW.plusSeconds(61L));
        rig.date();
        MatcherAssert.assertThat("asked again", rig.hosts.asked().size(), new IsEqual<>(2));
    }

    @Test
    void concurrentLookupsShareOneCall() throws Exception {
        final Rig rig = new Rig();
        final CompletableFuture<Response> gate = new CompletableFuture<>();
        rig.pending.set(gate);
        final CompletableFuture<Optional<Instant>> first = rig.lookup();
        final CompletableFuture<Optional<Instant>> second = rig.lookup();
        gate.complete(
            ResponseBuilder.ok().header(new LastModified(ReleaseSumsDateTest.NOW)).build()
        );
        first.get();
        second.get();
        MatcherAssert.assertThat("one call", rig.hosts.asked().size(), new IsEqual<>(1));
    }

    /**
     * Sums, host and clock.
     *
     * @since 2.2.21
     */
    private static final class Rig {

        /**
         * Hosts.
         */
        final FakeHosts hosts = new FakeHosts();

        /**
         * Now.
         */
        final AtomicReference<Instant> now = new AtomicReference<>(ReleaseSumsDateTest.NOW);

        /**
         * What the host answers.
         */
        final AtomicReference<Supplier<Response>> answer =
            new AtomicReference<>(() -> ResponseBuilder.ok().build());

        /**
         * An answer held back.
         */
        final AtomicReference<CompletableFuture<Response>> pending = new AtomicReference<>();

        /**
         * Counter of answers.
         */
        private final AtomicInteger count = new AtomicInteger();

        /**
         * The sums.
         */
        private final ReleaseSums sums;

        Rig() {
            final InMemoryStorage storage = new InMemoryStorage();
            storage.save(
                ReleasePath.parse(ReleaseSumsDateTest.PATH).orElseThrow().key(),
                new Content.From(new byte[] {1})
            ).join();
            this.hosts.serve(
                "releases.hashicorp.com",
                (line, headers, body) -> {
                    this.count.incrementAndGet();
                    final CompletableFuture<Response> held = this.pending.get();
                    final CompletableFuture<Response> res;
                    if (held == null) {
                        res = CompletableFuture.completedFuture(this.answer.get().get());
                    } else {
                        res = held;
                    }
                    return res;
                }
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
                    return Rig.this.now.get();
                }
            };
            this.sums = new ReleaseSums(
                new DownloadHosts(
                    this.hosts, Set.of("releases.hashicorp.com"),
                    URI.create("https://registry.example.com")
                ),
                storage, new ProviderTrust(new WatchedKeyring()), "tf", Runnable::run, clock
            );
        }

        CompletableFuture<Optional<Instant>> lookup() {
            return this.sums.storedRelease(
                ReleasePath.parse(ReleaseSumsDateTest.PATH).orElseThrow()
            );
        }

        Optional<Instant> date() throws Exception {
            return this.lookup().exceptionally(err -> Optional.empty()).get();
        }
    }
}
