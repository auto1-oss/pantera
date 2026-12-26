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

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.auth.AuthRefusal;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.settings.cache.CachedUsers;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.codec.digest.DigestUtils;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.keycloak.authorization.client.Configuration;

/**
 * Every password provider takes a login without a user name or a password
 * as no match: it answers empty, throws nothing, asks no identity provider
 * and notes no refusal. A request without a password field is malformed,
 * and the sign-in chain is never meant to see one; these are the second
 * line.
 *
 * @since 2.2.21
 */
final class NullCredentialsTest {

    @AfterEach
    void forget() {
        AuthRefusal.take();
    }

    @Test
    void envUserNeedsAPassword() {
        final Authentication env = new AuthFromEnv(
            Map.of(AuthFromEnv.ENV_NAME, "alice", "PANTERA_USER_PASS", "secret")
        );
        MatcherAssert.assertThat(
            "no password is no match",
            env.user("alice", null), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no user name is no match",
            env.user(null, "secret"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void storedUserNeedsAPassword() {
        final BlockingStorage asto = new BlockingStorage(new InMemoryStorage());
        asto.save(
            new Key.From("users/alice.yaml"),
            String.format("type: sha256\npass: %s\n", DigestUtils.sha256Hex("secret"))
                .getBytes(StandardCharsets.UTF_8)
        );
        asto.save(
            new Key.From("users/bob.yaml"), "type: plain\n".getBytes(StandardCharsets.UTF_8)
        );
        asto.save(
            new Key.From("users/null.yaml"),
            "type: plain\npass: secret\n".getBytes(StandardCharsets.UTF_8)
        );
        final Authentication storage = new AuthFromStorage(asto);
        MatcherAssert.assertThat(
            "no password is no match for a hashed password",
            storage.user("alice", null), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "nor for a user stored without a password",
            storage.user("bob", null), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no user name is no match, whatever users/null.yaml holds",
            storage.user(null, "secret"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void githubIsNotAskedWithoutCredentials() {
        final AtomicInteger asked = new AtomicInteger();
        final Authentication github = new GithubAuth(
            token -> {
                asked.incrementAndGet();
                return "alice";
            }
        );
        MatcherAssert.assertThat(
            "no token is no match",
            github.user("github.com/alice", null), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no user name is no match",
            github.user(null, "token"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("GitHub is not asked", asked.get(), new IsEqual<>(0));
    }

    @Test
    void keycloakIsNotAskedWithoutCredentials() throws Exception {
        final int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        final Authentication keycloak = new AuthFromKeycloak(
            new Configuration(
                "http://127.0.0.1:" + port, "realm", "client", Map.of("secret", "x"), null
            )
        );
        MatcherAssert.assertThat(
            "no password is no match",
            keycloak.user("alice", null), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no user name is no match",
            keycloak.user(null, "secret"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "Keycloak is not asked, so its outage is not reported",
            AuthRefusal.take(), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void oktaIsNotAskedWithoutCredentials() throws Exception {
        try (FakeOkta okta = new FakeOkta(200, "SUCCESS")) {
            final Authentication provider = new AuthFromOkta(
                new OktaOidcClient(
                    okta.url(), null, null, null, "client", "secret", null, null, null
                ),
                null
            );
            MatcherAssert.assertThat(
                "no password is no match",
                provider.user("alice@example.com", null), new IsEqual<>(Optional.empty())
            );
            MatcherAssert.assertThat(
                "no user name is no match",
                provider.user(null, "secret"), new IsEqual<>(Optional.empty())
            );
            MatcherAssert.assertThat(
                "Okta is not asked", okta.count(FakeOkta.AUTHN), new IsEqual<>(0L)
            );
        }
    }

    @Test
    void cacheDoesNotAnswerAMissingPassword() {
        final Authentication cached = new CachedUsers(
            (name, pass) -> {
                final Optional<AuthUser> res;
                if (Arrays.asList("alice", "null").equals(Arrays.asList(name, pass))) {
                    res = Optional.of(new AuthUser("alice", "test"));
                } else {
                    res = Optional.empty();
                }
                return res;
            }
        );
        MatcherAssert.assertThat(
            "the password 'null' signs in and is remembered",
            cached.user("alice", "null").isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "no password is not that password",
            cached.user("alice", null), new IsEqual<>(Optional.empty())
        );
    }
}
