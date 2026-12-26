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
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link ModuleCooldown#blockedStored}: the dates a stored archive
 * is judged by are kept for a while, a failed lookup too.
 *
 * @since 2.2.21
 */
final class ModuleCooldownTest {

    /**
     * Module version.
     */
    private static final ModuleCoordinates MODULE =
        new ModuleCoordinates("example", "net", "aws", "1.0.0");

    /**
     * Now, as the cooldown of the tests sees it.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    @Test
    void twoHitsWithinTheTimeToLiveAskTheRegistryOnce() throws Exception {
        final Rig rig = new Rig();
        MatcherAssert.assertThat(
            "the first hit is judged", rig.blocked(), new IsEqual<>(true)
        );
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofMinutes(9)));
        MatcherAssert.assertThat(
            "so is the second", rig.blocked(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat("one listing", rig.hosts.asked().size(), new IsEqual<>(1));
    }

    @Test
    void failedListingIsAskedOnceAndServesBothHits() throws Exception {
        final Rig rig = new Rig();
        rig.down.set(true);
        MatcherAssert.assertThat("served", rig.blocked(), new IsEqual<>(false));
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofSeconds(30)));
        MatcherAssert.assertThat("served again", rig.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat("one call", rig.hosts.asked().size(), new IsEqual<>(1));
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofSeconds(61)));
        rig.down.set(false);
        MatcherAssert.assertThat(
            "a failure is not kept past its time", rig.blocked(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat("asked again", rig.hosts.asked().size(), new IsEqual<>(2));
    }

    @Test
    void listWhoseDatesCouldNotBeHadIsKeptOnlyAsLongAsAFailure() throws Exception {
        final Rig rig = new Rig();
        rig.undated.set(true);
        rig.v2.set(false);
        MatcherAssert.assertThat("served", rig.blocked(), new IsEqual<>(false));
        final int asked = rig.hosts.asked().size();
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofSeconds(30)));
        MatcherAssert.assertThat("served again", rig.blocked(), new IsEqual<>(false));
        MatcherAssert.assertThat(
            "not asked within the minute", rig.hosts.asked().size(), new IsEqual<>(asked)
        );
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofSeconds(61)));
        rig.v2.set(true);
        MatcherAssert.assertThat(
            "with the dates back, a version inside the window is refused",
            rig.blocked(), new IsEqual<>(true)
        );
    }

    @Test
    void servedArchiveLogsNoWarnAndNotesNoReason() throws Exception {
        final Rig rig = new Rig();
        rig.down.set(true);
        final String slot = com.auto1.pantera.http.log.RequestReasons.instance().open();
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.terraform")) {
            final boolean refused = rig.gate.blockedStored(
                ModuleCooldownTest.MODULE,
                new Headers().add(com.auto1.pantera.http.log.RequestReasons.SLOT_HEADER, slot)
            ).get().isPresent();
            MatcherAssert.assertThat("served", refused, new IsEqual<>(false));
            MatcherAssert.assertThat(
                "no WARN or ERROR",
                logs.all().stream().filter(
                    ev -> "WARN".equals(ev.get("log.level")) || "ERROR".equals(ev.get("log.level"))
                ).count(),
                new IsEqual<>(0L)
            );
        }
        MatcherAssert.assertThat(
            "no reason noted for a served archive",
            com.auto1.pantera.http.log.RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void hitAfterTheTimeToLiveAsksAgain() throws Exception {
        final Rig rig = new Rig();
        rig.blocked();
        rig.now.set(ModuleCooldownTest.NOW.plus(Duration.ofMinutes(11)));
        rig.blocked();
        MatcherAssert.assertThat("asked again", rig.hosts.asked().size(), new IsEqual<>(2));
    }

    /**
     * Registry, clock and cooldown of a module.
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
        final AtomicReference<Instant> now = new AtomicReference<>(ModuleCooldownTest.NOW);

        /**
         * Whether the registry fails.
         */
        final AtomicBoolean down = new AtomicBoolean();

        /**
         * Whether the registry's v2 dates answer.
         */
        final AtomicBoolean v2 = new AtomicBoolean(true);

        /**
         * Whether the versions list carries no dates.
         */
        final AtomicBoolean undated = new AtomicBoolean();

        /**
         * Cooldown of the module.
         */
        private final ModuleCooldown gate;

        Rig() {
            this.hosts.serve(
                "registry.example.com",
                (line, headers, body) -> {
                    final Response res;
                    if (line.uri().getPath().startsWith("/v2/")) {
                        if (this.v2.get()) {
                            res = ResponseBuilder.ok().jsonBody(
                                Json.createObjectBuilder().add(
                                    "included",
                                    Json.createArrayBuilder().add(
                                        Json.createObjectBuilder()
                                            .add("type", "module-versions")
                                            .add(
                                                "attributes",
                                                Json.createObjectBuilder()
                                                    .add("version", "1.0.0")
                                                    .add(
                                                        "published-at",
                                                        ModuleCooldownTest.NOW
                                                            .minus(Duration.ofDays(2)).toString()
                                                    )
                                            )
                                    )
                                ).build()
                            ).build();
                        } else {
                            res = ResponseBuilder.internalError().build();
                        }
                    } else if (this.down.get()) {
                        res = ResponseBuilder.internalError().build();
                    } else {
                        res = ResponseBuilder.ok().jsonBody(
                            Json.createObjectBuilder().add(
                                "modules",
                                Json.createArrayBuilder().add(
                                    Json.createObjectBuilder().add(
                                        "versions",
                                        Json.createArrayBuilder().add(
                                            Rig.version(this.undated.get())
                                        )
                                    )
                                )
                            ).build()
                        ).build();
                    }
                    return CompletableFuture.completedFuture(res);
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
            this.gate = new ModuleCooldown(
                new RegistryClient(
                    this.hosts.https("registry.example.com"), clock,
                    URI.create("https://registry.example.com")
                ),
                new ProviderDownloadSliceTest.Cool(), () -> Duration.ofDays(7), "tf", clock
            );
        }

        /**
         * The version in the registry's list.
         *
         * @param undated Whether it has no date
         * @return Version
         */
        private static javax.json.JsonObjectBuilder version(final boolean undated) {
            final javax.json.JsonObjectBuilder res =
                Json.createObjectBuilder().add("version", "1.0.0");
            if (!undated) {
                res.add(
                    "discovered",
                    ModuleCooldownTest.NOW.minus(Duration.ofDays(2)).toString()
                );
            }
            return res;
        }

        /**
         * Whether a stored archive of the module is refused now.
         *
         * @return True for a refusal
         * @throws Exception On failure
         */
        boolean blocked() throws Exception {
            return this.gate.blockedStored(ModuleCooldownTest.MODULE, new Headers())
                .get().isPresent();
        }
    }
}
