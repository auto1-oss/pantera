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
package com.auto1.pantera.cooldown.response;

import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.log.RequestReasons;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * The one rule for a version cooldown could not check: a download of a
 * version that is not cached is refused, a list decides by the release date
 * alone.
 *
 * @since 2.2.21
 */
final class CooldownVerdictsTest {

    /**
     * Time of the requests.
     */
    private static final Instant NOW = Instant.parse("2026-12-13T12:00:00Z");

    /**
     * Cooldown window.
     */
    private static final Duration WINDOW = Duration.ofDays(7);

    @Test
    void refusesADownloadOnlyWhenNotCheckedAndNotCached() {
        MatcherAssert.assertThat(
            "not checked, not cached: refused",
            CooldownVerdicts.refusesDownload(CooldownResult.unchecked(), false),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "not checked, cached: served",
            CooldownVerdicts.refusesDownload(CooldownResult.unchecked(), true),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a verdict is no refusal of this kind",
            CooldownVerdicts.refusesDownload(CooldownResult.allowed(), false),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a block is answered as a block",
            CooldownVerdicts.refusesDownload(
                CooldownResult.blocked(CooldownVerdictsTest.block()), false
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void refusalSaysCooldownIsUnavailable() {
        final RequestReasons reasons = RequestReasons.instance();
        final String slot = reasons.open();
        final Response rsp = CooldownVerdicts.unavailable(
            CooldownVerdictsTest.request(), new Headers().add(RequestReasons.SLOT_HEADER, slot)
        );
        MatcherAssert.assertThat(
            "403", rsp.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "marker",
            rsp.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("unavailable"))
        );
        MatcherAssert.assertThat(
            "short Retry-After",
            rsp.headers().values("Retry-After"),
            new IsEqual<>(List.of("30"))
        );
        MatcherAssert.assertThat(
            "reason noted",
            reasons.close(slot),
            new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
    }

    @Test
    void refusalIsAudited() throws Exception {
        try (com.auto1.pantera.http.log.LogCapture audit =
            com.auto1.pantera.http.log.LogCapture.of("artifact.audit")) {
            CooldownVerdicts.unavailable(CooldownVerdictsTest.request(), Headers.EMPTY);
            final List<java.util.Map<String, Object>> access = audit.action("artifact_access");
            MatcherAssert.assertThat("one access record", access.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "a failure", access.get(0).get("event.outcome"), new IsEqual<>("failure")
            );
            MatcherAssert.assertThat(
                "why",
                access.get(0).get("event.reason"), new IsEqual<>("cooldown_unavailable")
            );
            MatcherAssert.assertThat(
                "of the version",
                access.get(0).get("package.version"), new IsEqual<>("1.3.0")
            );
        }
    }

    @Test
    void allHiddenListSaysWhetherCooldownCouldCheck() {
        MatcherAssert.assertThat(
            "could not check", CooldownVerdicts.allHidden(true), new IsEqual<>("unavailable")
        );
        MatcherAssert.assertThat(
            "blocked", CooldownVerdicts.allHidden(false), new IsEqual<>("all-blocked")
        );
    }

    @Test
    void windowHasNoDefault() {
        final CooldownService service = new CooldownService() {
            @Override
            public CompletableFuture<CooldownResult> evaluate(
                final CooldownRequest request,
                final com.auto1.pantera.cooldown.api.CooldownInspector inspector
            ) {
                return CompletableFuture.completedFuture(CooldownResult.unchecked());
            }

            @Override
            public CompletableFuture<Void> unblock(
                final String type, final String name, final String artifact,
                final String version, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> unblockAll(
                final String type, final String name, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<List<CooldownBlock>> activeBlocks(
                final String type, final String name
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        org.junit.jupiter.api.Assertions.assertThrows(
            UnsupportedOperationException.class,
            () -> service.window(CooldownVerdictsTest.request())
        );
    }

    @Test
    void listFollowsAVerdict() {
        MatcherAssert.assertThat(
            "a blocked version is hidden",
            CooldownVerdictsTest.hides(
                CooldownResult.blocked(CooldownVerdictsTest.block()),
                CompletableFuture.completedFuture(Optional.of(Instant.EPOCH))
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "an allowed version stays, however young",
            CooldownVerdictsTest.hides(
                CooldownResult.allowed(),
                CompletableFuture.completedFuture(Optional.of(CooldownVerdictsTest.NOW))
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void listDecidesByDateWhenNotChecked() {
        MatcherAssert.assertThat(
            "released before the window: kept",
            CooldownVerdictsTest.hides(
                CooldownResult.unchecked(),
                CompletableFuture.completedFuture(
                    Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(30)))
                )
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "released inside the window: hidden",
            CooldownVerdictsTest.hides(
                CooldownResult.unchecked(),
                CompletableFuture.completedFuture(
                    Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(1)))
                )
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "date lookup failed: hidden",
            CooldownVerdictsTest.hides(
                CooldownResult.unchecked(),
                CompletableFuture.failedFuture(new IllegalStateException("registry down"))
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "no date at all: kept",
            CooldownVerdictsTest.hides(
                CooldownResult.unchecked(),
                CompletableFuture.completedFuture(Optional.empty())
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void listAsksTheDateOnlyWhenNotChecked() {
        final AtomicInteger asked = new AtomicInteger();
        CooldownVerdicts.listHides(
            CooldownResult.allowed(),
            () -> {
                asked.incrementAndGet();
                return CompletableFuture.completedFuture(Optional.empty());
            },
            CooldownVerdictsTest.WINDOW, CooldownVerdictsTest.NOW
        ).join();
        MatcherAssert.assertThat(asked.get(), new IsEqual<>(0));
    }

    @Test
    void listTakesTheWindowOfTheService() {
        final CooldownService service = new CooldownService() {
            @Override
            public CompletableFuture<CooldownResult> evaluate(
                final CooldownRequest request,
                final com.auto1.pantera.cooldown.api.CooldownInspector inspector
            ) {
                return CompletableFuture.completedFuture(CooldownResult.unchecked());
            }

            @Override
            public Duration window(final CooldownRequest request) {
                return Duration.ofDays(60);
            }

            @Override
            public CompletableFuture<Void> unblock(
                final String type, final String name, final String artifact,
                final String version, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> unblockAll(
                final String type, final String name, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<List<CooldownBlock>> activeBlocks(
                final String type, final String name
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        MatcherAssert.assertThat(
            CooldownVerdicts.listHides(
                service, CooldownVerdictsTest.request(), CooldownResult.unchecked(),
                () -> CompletableFuture.completedFuture(
                    Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(30)))
                )
            ).join(),
            new IsEqual<>(true)
        );
    }

    @Test
    void listHidesWhenTheDateLookupThrows() {
        MatcherAssert.assertThat(
            CooldownVerdicts.listHides(
                CooldownResult.unchecked(),
                () -> {
                    throw new IllegalStateException("cannot ask");
                },
                CooldownVerdictsTest.WINDOW, CooldownVerdictsTest.NOW
            ).join(),
            new IsEqual<>(true)
        );
    }

    @Test
    void listShowsAVersionReleasedBeforeTheWindowWithoutAsking() {
        final CooldownService week = CooldownVerdictsTest.windowed(Duration.ofDays(7));
        MatcherAssert.assertThat(
            "released before the window",
            CooldownVerdicts.releasedBeforeWindow(
                week, CooldownVerdictsTest.request(),
                Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(30)))
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "released as the window opens",
            CooldownVerdicts.releasedBeforeWindow(
                week, CooldownVerdictsTest.request(),
                Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(7)))
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "released inside the window: cooldown decides",
            CooldownVerdicts.releasedBeforeWindow(
                week, CooldownVerdictsTest.request(),
                Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(1)))
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "no date: cooldown decides",
            CooldownVerdicts.releasedBeforeWindow(
                week, CooldownVerdictsTest.request(), Optional.empty()
            ),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "cooldown does not apply (no window): shown",
            CooldownVerdicts.releasedBeforeWindow(
                CooldownVerdictsTest.windowed(Duration.ZERO), CooldownVerdictsTest.request(),
                Optional.of(CooldownVerdictsTest.NOW)
            ),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a service that does not tell its window: cooldown decides",
            CooldownVerdicts.releasedBeforeWindow(
                CooldownVerdictsTest.windowed(null), CooldownVerdictsTest.request(),
                Optional.of(CooldownVerdictsTest.NOW.minus(Duration.ofDays(30)))
            ),
            new IsEqual<>(false)
        );
    }

    /**
     * A service with the given window, or one that does not tell its window
     * when null.
     *
     * @param window Window, or null
     * @return Service
     */
    private static CooldownService windowed(final Duration window) {
        return new CooldownService() {
            @Override
            public CompletableFuture<CooldownResult> evaluate(
                final CooldownRequest request,
                final com.auto1.pantera.cooldown.api.CooldownInspector inspector
            ) {
                return CompletableFuture.completedFuture(CooldownResult.allowed());
            }

            @Override
            public Duration window(final CooldownRequest request) {
                if (window == null) {
                    throw new UnsupportedOperationException("no window");
                }
                return window;
            }

            @Override
            public CompletableFuture<Void> unblock(
                final String type, final String name, final String artifact,
                final String version, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> unblockAll(
                final String type, final String name, final String actor
            ) {
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<List<CooldownBlock>> activeBlocks(
                final String type, final String name
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }

    private static boolean hides(
        final CooldownResult result, final CompletableFuture<Optional<Instant>> date
    ) {
        return CooldownVerdicts.listHides(
            result, () -> date, CooldownVerdictsTest.WINDOW, CooldownVerdictsTest.NOW
        ).join();
    }

    private static CooldownRequest request() {
        return new CooldownRequest(
            "npm-proxy", "npm", "left-pad", "1.3.0", "alice", CooldownVerdictsTest.NOW
        );
    }

    private static CooldownBlock block() {
        return new CooldownBlock(
            "npm-proxy", "npm", "left-pad", "1.3.0", CooldownReason.FRESH_RELEASE,
            CooldownVerdictsTest.NOW, CooldownVerdictsTest.NOW.plus(Duration.ofDays(1)),
            List.of()
        );
    }
}
