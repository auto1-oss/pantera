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
package com.auto1.pantera.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.auth.failedlogins.InMemoryFailedLoginStore;
import com.auto1.pantera.auth.failedlogins.LoginOrigin;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.auth.AuthRefusal;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.PasswordCheck;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A locked user's token is refused as locked, on every path that checks a
 * token: a Bearer token of a repository request, an API key sent as a
 * password, a session of the management API.
 *
 * @since 2.2.15
 */
final class TokenOfLockedUserTest {

    /**
     * Signing algorithm.
     */
    private Algorithm algorithm;

    /**
     * Key that verifies the tokens.
     */
    private RSAPublicKey key;

    /**
     * Handler of an installation in which alice is locked.
     */
    private UnifiedJwtAuthHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair pair = gen.generateKeyPair();
        this.key = (RSAPublicKey) pair.getPublic();
        this.algorithm = Algorithm.RSA256(this.key, (RSAPrivateKey) pair.getPrivate());
        this.handler = new UnifiedJwtAuthHandler(
            this.key, null, null,
            new UserEnabledCheck() {
                @Override
                public boolean isEnabled(final String username) {
                    return true;
                }

                @Override
                public boolean isLocked(final String username) {
                    return "alice".equals(username);
                }
            }
        );
        AuthRefusal.take();
    }

    @Test
    void tokenOfALockedUserIsRefusedAsLocked() {
        final PasswordCheck.Outcome outcome =
            this.handler.check(this.token("alice", 3600L)).toCompletableFuture().join();
        final AuthRefusal refusal = outcome.refusal().orElseThrow();
        MatcherAssert.assertThat(
            "the token signs nobody in", outcome.user().isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the answer is 403", refusal.status(), new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "the reason is the lock", refusal.reason(), new IsEqual<>("account_locked")
        );
        MatcherAssert.assertThat(
            "and the text says so", refusal.message(), new IsEqual<>("Account locked")
        );
    }

    @Test
    void lockedUsersTokenOpensNoRepositoryAndNoApiSession() {
        final String token = this.token("alice", 3600L);
        MatcherAssert.assertThat(
            "repository path",
            this.handler.user(token).toCompletableFuture().join().isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "management API path",
            this.handler.validated(token).isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the API can tell the lock from an invalid token",
            this.handler.ownerLocked(token, "192.0.2.7"), new IsEqual<>(true)
        );
    }

    @Test
    void tokenOfAnotherUserIsAccepted() {
        final PasswordCheck.Outcome outcome =
            this.handler.check(this.token("bob", 3600L)).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "bob signs in",
            outcome.user().map(AuthUser::name), new IsEqual<>(Optional.of("bob"))
        );
        MatcherAssert.assertThat(
            "bob's token is not a locked one",
            this.handler.ownerLocked(this.token("bob", 3600L), "192.0.2.7"),
            new IsEqual<>(false)
        );
    }

    @Test
    void tokenThatCannotBeVerifiedIsAPlainFailedLogin() {
        MatcherAssert.assertThat(
            "an expired token of a locked user says nothing about the lock",
            this.handler.check(this.token("alice", -60L)).toCompletableFuture().join()
                .refusal().isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "nor does a string that is no token",
            this.handler.check("not-a-token").toCompletableFuture().join()
                .refusal().isPresent(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and neither names a locked owner",
            this.handler.ownerLocked("not-a-token", "")
                || this.handler.ownerLocked(this.token("alice", -60L), ""),
            new IsEqual<>(false)
        );
    }

    @Test
    void checkLeavesNothingOnTheCallingThread() {
        this.handler.check(this.token("alice", 3600L)).toCompletableFuture().join();
        this.handler.validated(this.token("alice", 3600L));
        MatcherAssert.assertThat(
            AuthRefusal.take().isPresent(), new IsEqual<>(false)
        );
    }

    @Test
    void tokenFromLockedAddressRefused() {
        final FailedLogins logins = TokenOfLockedUserTest.logins();
        TokenOfLockedUserTest.fail(logins, "192.0.2.66", 3);
        final PasswordCheck.Outcome outcome = this.locking(logins)
            .check(this.token("alice", 3600L), TokenOfLockedUserTest.from("192.0.2.66"))
            .toCompletableFuture().join();
        MatcherAssert.assertThat(
            "a token sent from the address that is locked is refused as locked",
            List.of(
                String.valueOf(outcome.user().isPresent()),
                outcome.refusal().map(AuthRefusal::reason).orElse("none")
            ),
            new IsEqual<>(List.of("false", "account_locked"))
        );
        MatcherAssert.assertThat(
            "and the API can tell the lock there",
            this.locking(logins).ownerLocked(this.token("alice", 3600L), "192.0.2.66"),
            new IsEqual<>(true)
        );
    }

    @Test
    void tokenFromOtherAddressAccepted() {
        final FailedLogins logins = TokenOfLockedUserTest.logins();
        TokenOfLockedUserTest.fail(logins, "192.0.2.66", 3);
        final UnifiedJwtAuthHandler locking = this.locking(logins);
        MatcherAssert.assertThat(
            "the user's own machine keeps its session",
            locking.check(this.token("alice", 3600L), TokenOfLockedUserTest.from("198.51.100.9"))
                .toCompletableFuture().join().user().map(AuthUser::name),
            new IsEqual<>(Optional.of("alice"))
        );
        MatcherAssert.assertThat(
            "and its owner is not locked there",
            locking.ownerLocked(this.token("alice", 3600L), "198.51.100.9"),
            new IsEqual<>(false)
        );
    }

    @Test
    void tokenRefusedEverywhereOnFullLock() {
        final FailedLogins logins = TokenOfLockedUserTest.logins();
        TokenOfLockedUserTest.fail(logins, "203.0.113.1", 1);
        TokenOfLockedUserTest.fail(logins, "203.0.113.2", 1);
        TokenOfLockedUserTest.fail(logins, "203.0.113.3", 1);
        final UnifiedJwtAuthHandler locking = this.locking(logins);
        final String token = this.token("alice", 3600L);
        MatcherAssert.assertThat(
            "an address that never failed, a request without one, and the API alike",
            List.of(
                locking.check(token, TokenOfLockedUserTest.from("198.51.100.9"))
                    .toCompletableFuture().join().refusal().map(AuthRefusal::reason)
                    .orElse("none"),
                locking.check(token, Headers.EMPTY).toCompletableFuture().join().refusal()
                    .map(AuthRefusal::reason).orElse("none"),
                String.valueOf(locking.validated(token).isPresent()),
                String.valueOf(locking.ownerLocked(token, "198.51.100.9"))
            ),
            new IsEqual<>(List.of("account_locked", "account_locked", "false", "true"))
        );
    }

    /**
     * Handler whose lock check is the failed logins, as the server wires it.
     *
     * @param logins Failed logins
     * @return Handler
     */
    private UnifiedJwtAuthHandler locking(final FailedLogins logins) {
        return new UnifiedJwtAuthHandler(
            this.key, null, null,
            new UserEnabledCheck() {
                @Override
                public boolean isEnabled(final String username) {
                    return true;
                }

                @Override
                public boolean isLocked(final String username) {
                    return logins.policy().lockAllCredentials() && logins.fullyLocked(username);
                }

                @Override
                public boolean isLocked(final String username, final String address) {
                    return logins.locked(username, address);
                }
            }
        );
    }

    private static FailedLogins logins() {
        return new FailedLogins(
            new InMemoryFailedLoginStore(), () -> new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false)
        );
    }

    private static void fail(final FailedLogins logins, final String address, final int times) {
        for (int idx = 0; idx < times; idx += 1) {
            logins.failed("alice", new LoginOrigin(address, "curl/8", "repository", "password"));
        }
    }

    private static Headers from(final String address) {
        return Headers.from(EcsLoggingSlice.CTX_CLIENT_IP_HEADER, address);
    }

    private String token(final String subject, final long ttl) {
        return JWT.create()
            .withSubject(subject)
            .withClaim("context", "test")
            .withClaim("type", "access")
            .withJWTId("00000000-0000-0000-0000-000000000001")
            .withExpiresAt(Instant.now().plusSeconds(ttl))
            .sign(this.algorithm);
    }
}
