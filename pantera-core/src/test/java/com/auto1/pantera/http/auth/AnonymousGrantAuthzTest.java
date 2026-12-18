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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.security.AnonymousAccessSlice;
import com.auto1.pantera.security.perms.Action;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import com.auto1.pantera.security.perms.EmptyPermissions;
import com.auto1.pantera.security.policy.Policy;
import java.security.Permission;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

/**
 * The anonymous grant of {@link AnonymousAccessSlice} in the authorization
 * slices: a request without credentials that carries it is served as
 * {@code anonymous}; credentials, valid or not, are checked as before.
 */
final class AnonymousGrantAuthzTest {

    /**
     * Headers the origin slice was called with, or null.
     */
    private final AtomicReference<Headers> seen = new AtomicReference<>();

    @Test
    void combinedAuthzServesGrantedAnonymousRead() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            get(), new Headers().add(AnonymousAccessSlice.GRANT, "repo"), Content.EMPTY
        ).join();
        MatcherAssert.assertThat("status", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("login", this.seenLogin(), new IsEqual<>("anonymous"));
    }

    @Test
    void wrongCredentialsStill401WithGrant() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            get(),
            new Headers()
                .add(new Authorization.Basic("alice", "bad"))
                .add(AnonymousAccessSlice.GRANT, "repo"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "wrong credentials are refused, whatever grant came with them",
            res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the origin is never called", this.seen.get(), new IsNull<>()
        );
    }

    @Test
    void malformedCredentialsStill401WithGrant() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            get(),
            new Headers()
                .add("Authorization", "Bearer")
                .add(AnonymousAccessSlice.GRANT, "repo"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a request that sent credentials is not served as anonymous",
            res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the origin is never called", this.seen.get(), new IsNull<>()
        );
    }

    @Test
    void combinedAuthzWithoutGrantStill401() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(get(), new Headers(), Content.EMPTY).join();
        MatcherAssert.assertThat(
            "no credentials and no grant is challenged",
            res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the challenge is sent",
            res.headers().find("WWW-Authenticate").isEmpty(), new IsEqual<>(false)
        );
    }

    @Test
    void authzSliceSameAsCombined() {
        final Slice slice = new AuthzSlice(
            this.ok(), new CombinedAuthScheme(denyAllBasic(), denyAllTokens()),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            get(), new Headers().add(AnonymousAccessSlice.GRANT, "repo"), Content.EMPTY
        ).join();
        MatcherAssert.assertThat("status", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("login", this.seenLogin(), new IsEqual<>("anonymous"));
    }

    @Test
    void authzSliceWrongCredentialsStill401WithGrant() {
        final Slice slice = new AuthzSlice(
            this.ok(), new CombinedAuthScheme(denyAllBasic(), denyAllTokens()),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            get(),
            new Headers()
                .add(new Authorization.Basic("alice", "bad"))
                .add(AnonymousAccessSlice.GRANT, "repo"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "wrong credentials are refused, whatever grant came with them",
            res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the origin is never called", this.seen.get(), new IsNull<>()
        );
    }

    @Test
    void grantedLoginReplacesClientLogin() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        slice.response(
            get(),
            new Headers()
                .add("Pantera_Login", "admin")
                .add(AnonymousAccessSlice.GRANT, "repo"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            this.seen.get().values(AuthzSlice.LOGIN_HDR), new IsEqual<>(List.of("anonymous"))
        );
    }

    @Test
    void combinedAuthzChallengesGrantedDelete() {
        final Slice slice = new CombinedAuthzSlice(
            this.ok(), denyAllBasic(), denyAllTokens(),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            new RequestLine(RqMethod.DELETE, "/x"),
            new Headers().add(AnonymousAccessSlice.GRANT, "repo"), Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a grant never covers a delete", res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the challenge is sent",
            res.headers().find("WWW-Authenticate").isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the origin is never called", this.seen.get(), new IsNull<>()
        );
    }

    @Test
    void authzSliceChallengesGrantedDelete() {
        final Slice slice = new AuthzSlice(
            this.ok(), new CombinedAuthScheme(denyAllBasic(), denyAllTokens()),
            new OperationControl(denyAll(), read())
        );
        final Response res = slice.response(
            new RequestLine(RqMethod.DELETE, "/x"),
            new Headers().add(AnonymousAccessSlice.GRANT, "repo"), Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a grant never covers a delete", res.status(), new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the origin is never called", this.seen.get(), new IsNull<>()
        );
    }

    /**
     * Origin that answers 200 and keeps the headers it was called with.
     * @return Slice
     */
    private Slice ok() {
        return (line, headers, body) -> {
            this.seen.set(headers);
            return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
        };
    }

    /**
     * The login the origin was called with.
     * @return Value of {@code pantera_login}
     */
    private String seenLogin() {
        return this.seen.get().find(AuthzSlice.LOGIN_HDR).get(0).getValue();
    }

    private static RequestLine get() {
        return new RequestLine(RqMethod.GET, "/x");
    }

    private static Authentication denyAllBasic() {
        return (name, pass) -> Optional.empty();
    }

    private static TokenAuthentication denyAllTokens() {
        return token -> CompletableFuture.completedFuture(Optional.empty());
    }

    private static Policy<?> denyAll() {
        return user -> EmptyPermissions.INSTANCE;
    }

    private static Permission read() {
        return new AdapterBasicPermission("repo", Action.Standard.READ);
    }
}
