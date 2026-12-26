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
package com.auto1.pantera.npm.http.auth;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.AuthzSlice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link JwtWhoAmISlice}.
 *
 * @since 2.2.21
 */
final class JwtWhoAmISliceTest {

    @Test
    void namesTheAuthenticatedUser() {
        final Response res = JwtWhoAmISliceTest.whoami("alice");
        MatcherAssert.assertThat(
            "an authenticated user is answered", res.status().code(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the name", res.body().asString(), new StringContains("\"username\":\"alice\"")
        );
    }

    @Test
    void whoamiAnonymous401() {
        MatcherAssert.assertThat(
            "anonymous is no logged-in user",
            JwtWhoAmISliceTest.whoami(AuthUser.ANONYMOUS.name()).status().code(),
            new IsEqual<>(401)
        );
    }

    private static Response whoami(final String login) {
        return new JwtWhoAmISlice().response(
            new RequestLine(RqMethod.GET, "/-/whoami"),
            new Headers().add(AuthzSlice.LOGIN_HDR, login), Content.EMPTY
        ).join();
    }
}
