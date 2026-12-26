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
package com.auto1.pantera.api.v1;

import com.auto1.pantera.LogCapture;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.auth.MustChangePassword;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The decision of the {@code /api/v1/*} filter for a user who must change the
 * password, with the flag faked: no database.
 *
 * @since 2.2.21
 */
final class PasswordChangeGateTest {

    /**
     * Logger of the gate's records.
     */
    private static final String LOGGER = "com.auto1.pantera.api.v1";

    /**
     * Request context of the records.
     */
    private static final AuditContext AUDIT = new AuditContext("trace-1", "192.0.2.7");

    @ParameterizedTest
    @CsvSource({
        "PUT, /api/v1/users/x",
        "POST, /api/v1/admin/pgp-keys",
        "GET, /api/v1/repositories",
        "POST, /api/v1/users/bob/password",
        "POST, /api/v1/users/admin/password/x",
        "POST, /api/v1/users/admin%2Fx/password",
        "POST, /api/v1/users/ADMIN/password",
        "POST, /api/v1/users/Admin/password",
        "PUT, /api/v1/users/admin/password",
        "POST, /api/v1/auth/me",
        "GET, /api/v1/auth/refresh",
        "HEAD, /api/v1/auth/me",
        "POST, /api/v1/auth/token/generate",
        "GET, /api/v1/auth/tokens",
        "POST, /api/v1/admin/revoke-user/admin"
    })
    void flaggedUserIsRefused(final String method, final String path) {
        MatcherAssert.assertThat(
            new PasswordChangeGate(user -> true).refuses(
                HttpMethod.valueOf(method), path, "admin", PasswordChangeGateTest.AUDIT
            ),
            new IsEqual<>(true)
        );
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /api/v1/auth/me, admin",
        "GET, /api/v1/auth/me/, admin",
        "POST, /api/v1/auth/refresh, admin",
        "POST, /api/v1/users/admin/password, admin",
        "POST, /api/v1/users/admin/password/, admin",
        "POST, /api/v1/users/jo%40example.com/password, jo@example.com",
        "POST, /api/v1/users/a+b/password, a+b",
        "POST, /api/v1/users/a%2Fb/password, a/b"
    })
    void flaggedUserReachesWhatTheChangeNeeds(
        final String method, final String path, final String user
    ) {
        final AtomicInteger asked = new AtomicInteger();
        final boolean refused = new PasswordChangeGate(
            name -> {
                asked.incrementAndGet();
                return true;
            }
        ).refuses(HttpMethod.valueOf(method), path, user, PasswordChangeGateTest.AUDIT);
        MatcherAssert.assertThat("the request passes", refused, new IsEqual<>(false));
        MatcherAssert.assertThat(
            "the flag is not looked up for a request that passes anyway",
            asked.get(), new IsEqual<>(0)
        );
    }

    @ParameterizedTest
    @CsvSource({
        "PUT, /api/v1/users/x",
        "POST, /api/v1/admin/pgp-keys",
        "GET, /api/v1/repositories",
        "POST, /api/v1/users/bob/password",
        "GET, /api/v1/auth/me",
        "POST, /api/v1/auth/refresh",
        "POST, /api/v1/users/admin/password"
    })
    void userWithoutTheFlagPassesEverywhere(final String method, final String path) {
        MatcherAssert.assertThat(
            new PasswordChangeGate(user -> false).refuses(
                HttpMethod.valueOf(method), path, "admin", PasswordChangeGateTest.AUDIT
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void serverWithoutDatabaseRefusesNothing() {
        MatcherAssert.assertThat(
            new PasswordChangeGate(MustChangePassword.NONE).refuses(
                HttpMethod.PUT, "/api/v1/users/x", "admin", PasswordChangeGateTest.AUDIT
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void flagOfTheSignedInUserIsAsked() {
        MatcherAssert.assertThat(
            new PasswordChangeGate("carol"::equals).refuses(
                HttpMethod.GET, "/api/v1/repositories", "carol", PasswordChangeGateTest.AUDIT
            ),
            new IsEqual<>(true)
        );
    }

    @Test
    void lookupThatFailsLetsTheRequestThroughWithAWarning() {
        try (LogCapture logs = LogCapture.of(PasswordChangeGateTest.LOGGER)) {
            final boolean refused = new PasswordChangeGate(
                user -> {
                    throw new IllegalStateException("connection refused");
                }
            ).refuses(HttpMethod.PUT, "/api/v1/users/x", "admin", PasswordChangeGateTest.AUDIT);
            MatcherAssert.assertThat(
                "a flag that cannot be read locks nobody out", refused, new IsEqual<>(false)
            );
            final List<Map<String, Object>> checks = logs.action("password_change_check");
            MatcherAssert.assertThat("one record of the check", checks.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "a warning", String.valueOf(checks.get(0).get("log.level")), new IsEqual<>("WARN")
            );
            MatcherAssert.assertThat(
                "naming the user", checks.get(0).get("user.name"), new IsEqual<>("admin")
            );
            MatcherAssert.assertThat(
                "of the request", checks.get(0).get("trace.id"), new IsEqual<>("trace-1")
            );
        }
    }

    @Test
    void refusalIsLoggedWithItsReason() {
        try (LogCapture logs = LogCapture.of(PasswordChangeGateTest.LOGGER)) {
            new PasswordChangeGate(user -> true).refuses(
                HttpMethod.PUT, "/api/v1/users/x", "admin", PasswordChangeGateTest.AUDIT
            );
            final List<Map<String, Object>> refusals = logs.action("api_request");
            MatcherAssert.assertThat("one record", refusals.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "with the reason", refusals.get(0).get("event.reason"),
                new IsEqual<>("password_change_required")
            );
            MatcherAssert.assertThat(
                "the user", refusals.get(0).get("user.name"), new IsEqual<>("admin")
            );
            MatcherAssert.assertThat(
                "the status", refusals.get(0).get("http.response.status_code"),
                new IsEqual<>(403)
            );
            MatcherAssert.assertThat(
                "and the path", refusals.get(0).get("url.path"), new IsEqual<>("/api/v1/users/x")
            );
        }
    }

    @Test
    void lookupDoesNotRunOnAnEventLoopThread() throws Exception {
        final Vertx vertx = Vertx.vertx();
        try {
            final AtomicBoolean onLoop = new AtomicBoolean();
            final AtomicInteger asked = new AtomicInteger();
            final PasswordChangeGate gate = new PasswordChangeGate(
                user -> {
                    asked.incrementAndGet();
                    onLoop.set(Context.isOnEventLoopThread());
                    return true;
                }
            );
            final CompletableFuture<PasswordChangeGate.Lookup> done = new CompletableFuture<>();
            // The request of the filter arrives on an event loop.
            vertx.runOnContext(
                none -> gate.lookupAsync(HttpMethod.GET, "/api/v1/repositories", "admin")
                    .whenComplete(
                        (found, err) -> {
                            if (err == null) {
                                done.complete(found);
                            } else {
                                done.completeExceptionally(err);
                            }
                        }
                    )
            );
            final PasswordChangeGate.Lookup found = done.get(10L, TimeUnit.SECONDS);
            MatcherAssert.assertThat(
                "the gate refuses by what was read",
                gate.refuses(
                    HttpMethod.GET, "/api/v1/repositories", "admin",
                    PasswordChangeGateTest.AUDIT, found
                ),
                new IsEqual<>(true)
            );
            MatcherAssert.assertThat("the flag is looked up", asked.get(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "the lookup did not run on an event loop thread", onLoop.get(), new IsEqual<>(false)
            );
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10L, TimeUnit.SECONDS);
        }
    }
}
