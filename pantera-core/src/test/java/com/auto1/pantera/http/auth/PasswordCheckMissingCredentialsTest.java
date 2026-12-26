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
package com.auto1.pantera.http.auth;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Every login entry point checks a password through {@link PasswordCheck}:
 * a login without a user name or without a password never reaches the
 * sign-in chain, so no provider sees it and no failed login is counted.
 * An empty user name or password is a login the chain decides: a token
 * may be sent as the password with no user name.
 *
 * @since 2.2.21
 */
final class PasswordCheckMissingCredentialsTest {

    @Test
    void missingPasswordIsNotChecked() {
        final List<List<String>> asked = new ArrayList<>();
        final PasswordCheck.Outcome outcome =
            new PasswordCheck(PasswordCheckMissingCredentialsTest.chain(asked)).now("alice", null);
        MatcherAssert.assertThat(
            "no user", outcome.user(), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no refusal", outcome.refusal(), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the chain is not asked", asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void missingUserNameIsNotChecked() {
        final List<List<String>> asked = new ArrayList<>();
        final PasswordCheck.Outcome outcome =
            new PasswordCheck(PasswordCheckMissingCredentialsTest.chain(asked)).now(null, "secret");
        MatcherAssert.assertThat(
            "no user", outcome.user(), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "the chain is not asked", asked, new IsEqual<>(List.of())
        );
    }

    @Test
    void emptyCredentialsAreChecked() {
        final List<List<String>> asked = new ArrayList<>();
        new PasswordCheck(PasswordCheckMissingCredentialsTest.chain(asked)).now("", "a-token");
        new PasswordCheck(PasswordCheckMissingCredentialsTest.chain(asked)).now("alice", "");
        MatcherAssert.assertThat(
            asked, new IsEqual<>(List.of(Arrays.asList("", "a-token"), Arrays.asList("alice", "")))
        );
    }

    /**
     * A repository request whose Basic credentials have no {@code :}
     * carries no password: it is answered {@code 401} with a challenge, as
     * Basic authentication asks (RFC 7617), and the chain is not asked, so
     * nothing is counted.
     */
    @Test
    void basicCredentialsWithoutPasswordAreNotChecked() {
        final List<List<String>> asked = new ArrayList<>();
        final AuthScheme.Result result = new BasicAuthScheme(
            PasswordCheckMissingCredentialsTest.chain(asked)
        ).authenticate(
            Headers.from(
                new Header(
                    Authorization.NAME,
                    "Basic " + Base64.getEncoder()
                        .encodeToString("alice".getBytes(StandardCharsets.UTF_8))
                )
            ),
            new RequestLine(RqMethod.GET, "/repo/file.txt")
        ).toCompletableFuture().join();
        MatcherAssert.assertThat(
            "the credentials fail",
            result.status(), new IsEqual<>(AuthScheme.AuthStatus.FAILED)
        );
        MatcherAssert.assertThat(
            "the chain is not asked", asked, new IsEqual<>(List.of())
        );
    }

    /**
     * Sign-in chain that notes what it is asked and accepts nobody, noting a
     * refusal as the failed-logins guard does.
     *
     * @param asked Where the logins it is asked are noted
     * @return Chain
     */
    private static Authentication chain(final List<List<String>> asked) {
        return (name, pass) -> {
            asked.add(Arrays.asList(name, pass));
            new AuthRefusal(
                "account_locked", RsStatus.FORBIDDEN, 0L, "Account locked"
            ).note();
            return Optional.empty();
        };
    }
}
