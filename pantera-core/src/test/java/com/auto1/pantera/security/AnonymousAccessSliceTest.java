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
package com.auto1.pantera.security;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rt.MethodRule;
import com.auto1.pantera.http.rt.RtRule;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests for {@link AnonymousAccessSlice}.
 *
 * @since 2.2.0
 */
class AnonymousAccessSliceTest {

    @Test
    void allowsAnonymousReadOnPublicProxy() {
        final Response res = serve(
            AnonymousAccessSlice.Policy.proxyDefault(),
            "GET / HTTP/1.1",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            res.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void rejectsAnonymousReadOnPrivateRepo() {
        final Response res = serve(
            AnonymousAccessSlice.Policy.hostedDefault(),
            "GET / HTTP/1.1",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "Unauthenticated read on a private repo must be rejected with 401",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "The 401 must carry a WWW-Authenticate challenge so clients prompt for creds",
            res.headers().find("WWW-Authenticate").isEmpty(),
            new IsEqual<>(false)
        );
    }

    @Test
    void rejectsAnonymousWriteEvenOnPublicProxy() {
        // Default proxy policy: anonymous READ allowed, anonymous
        // WRITE always denied. PUT without auth must be 401.
        final Response res = serve(
            AnonymousAccessSlice.Policy.proxyDefault(),
            "PUT /artifact.jar HTTP/1.1",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "Anonymous write on public proxy must still be rejected",
            res.status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void allowsAuthorizedRequestRegardlessOfPolicy() {
        // The decorator must NOT inspect credentials — just delegate.
        // Real validation is the downstream auth slice's job.
        final Response res = serve(
            AnonymousAccessSlice.Policy.hostedDefault(),
            "GET / HTTP/1.1",
            Headers.from("Authorization", "Basic c3VwZXItbWFuOmt5cnB0b25pdGU=")
        );
        MatcherAssert.assertThat(
            "Request with Authorization header must pass through to the downstream slice",
            res.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void allowsAuthorizedWriteAgainstHostedRepo() {
        final Response res = serve(
            AnonymousAccessSlice.Policy.hostedDefault(),
            "PUT /artifact.jar HTTP/1.1",
            Headers.from("Authorization", "Bearer xyz")
        );
        MatcherAssert.assertThat(
            res.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void treatsHeadAndOptionsAsReadMethods() {
        // HEAD and OPTIONS are RFC-safe; they share the anonymous-read
        // policy. Validate both.
        final Response headRes = serve(
            AnonymousAccessSlice.Policy.proxyDefault(),
            "HEAD /artifact.jar HTTP/1.1",
            Headers.EMPTY
        );
        final Response optionsRes = serve(
            AnonymousAccessSlice.Policy.proxyDefault(),
            "OPTIONS / HTTP/1.1",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "HEAD must be treated as a read and allowed on public proxy",
            headRes.status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "OPTIONS must be treated as a read and allowed on public proxy",
            optionsRes.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void treatsHeadAsReadOnPrivateRepo() {
        // HEAD on a private repo should hit the same 401 path as GET.
        final Response res = serve(
            AnonymousAccessSlice.Policy.hostedDefault(),
            "HEAD / HTTP/1.1",
            Headers.EMPTY
        );
        MatcherAssert.assertThat(
            res.status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void caseInsensitiveAuthorizationHeader() {
        // Some clients normalise the header name to "authorization"
        // before sending — the decorator must match case-insensitively.
        final Response res = serve(
            AnonymousAccessSlice.Policy.hostedDefault(),
            "GET / HTTP/1.1",
            Headers.from("authorization", "Bearer xyz")
        );
        MatcherAssert.assertThat(
            res.status().code(),
            new IsEqual<>(200)
        );
    }

    @Test
    void defaultsAreSpecCorrect() {
        MatcherAssert.assertThat(
            "Proxy default anon-read must be true",
            AnonymousAccessSlice.Policy.proxyDefault().anonymousRead(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "Proxy default anon-write must be false",
            AnonymousAccessSlice.Policy.proxyDefault().anonymousWrite(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "Hosted default anon-read must be false",
            AnonymousAccessSlice.Policy.hostedDefault().anonymousRead(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "Hosted default anon-write must be false",
            AnonymousAccessSlice.Policy.hostedDefault().anonymousWrite(),
            new IsEqual<>(false)
        );
    }

    @Test
    void passesSelfAuthenticatingRequestsThroughOnPrivateRepo() {
        final Slice inner = (line, hdrs, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.created().build());
        final AnonymousAccessSlice slice = new AnonymousAccessSlice(
            inner, AnonymousAccessSlice.Policy.hostedDefault(), "test-repo",
            new RtRule.All(
                MethodRule.PUT, new RtRule.ByPath(".*/-/user/org\\.couchdb\\.user:.+")
            )
        );
        MatcherAssert.assertThat(
            "a credential-bootstrap request carrying its own credentials reaches the slice",
            slice.response(
                RequestLine.from("PUT /npm/-/user/org.couchdb.user:alice HTTP/1.1"),
                Headers.EMPTY, Content.EMPTY
            ).join().status().code(),
            new IsEqual<>(201)
        );
        MatcherAssert.assertThat(
            "every other anonymous write is still rejected",
            slice.response(
                RequestLine.from("PUT /npm/some-pkg HTTP/1.1"), Headers.EMPTY, Content.EMPTY
            ).join().status().code(),
            new IsEqual<>(401)
        );
    }

    @Test
    void grantStrippedFromSelfAuthenticatingRequest() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        new AnonymousAccessSlice(
            (line, hdrs, body) -> {
                seen.set(hdrs);
                return CompletableFuture.completedFuture(ResponseBuilder.created().build());
            },
            AnonymousAccessSlice.Policy.proxyDefault(), "test-repo",
            new RtRule.All(
                MethodRule.PUT, new RtRule.ByPath(".*/-/user/org\\.couchdb\\.user:.+")
            )
        ).response(
            RequestLine.from("PUT /npm/-/user/org.couchdb.user:alice HTTP/1.1"),
            new Headers().add("x-pantera-anonymous", "other-repo"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "a request that brings its own credentials carries no grant",
            seen.get().find(AnonymousAccessSlice.GRANT).isEmpty(),
            new IsEqual<>(true)
        );
    }

    @Test
    void grantStampedWhenAnonymousReadAllowed() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.capture(
            AnonymousAccessSlice.Policy.proxyDefault(), "GET /a.jar HTTP/1.1",
            new Headers().add("x-pantera-anonymous", "other"), seen
        );
        MatcherAssert.assertThat(
            "an anonymous read the repository allows reaches the slice",
            res.status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the request carries the grant of this repository, once, not the one it came with",
            seen.get().values(AnonymousAccessSlice.GRANT),
            new IsEqual<>(List.of("test-repo"))
        );
        MatcherAssert.assertThat(
            "the authorization slices see the grant",
            AnonymousAccessSlice.granted(RequestLine.from("GET /a.jar HTTP/1.1"), seen.get()),
            new IsEqual<>(true)
        );
    }

    @Test
    void anonymousDeleteRefusedWithAnonymousWrite() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.capture(
            new AnonymousAccessSlice.Policy(true, true), "DELETE /a.jar HTTP/1.1",
            new Headers(), seen
        );
        MatcherAssert.assertThat(
            "anonymous_write covers uploads, never a delete",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the client is asked for credentials",
            res.headers().find("WWW-Authenticate").isEmpty(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the delete never reaches the slice",
            seen.get(),
            new IsNull<>()
        );
    }

    @Test
    void readLikePostGetsGrantWhenAnonymousReadAllowed() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.readLike(
            AnonymousAccessSlice.Policy.proxyDefault(), "POST /audit HTTP/1.1", seen
        );
        MatcherAssert.assertThat(
            "a POST that reads in meaning is served on a readable repository",
            res.status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "with the grant",
            seen.get().values(AnonymousAccessSlice.GRANT),
            new IsEqual<>(List.of("test-repo"))
        );
    }

    @Test
    void readLikePostOnPrivateRepoIs401() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.readLike(
            AnonymousAccessSlice.Policy.hostedDefault(), "POST /audit HTTP/1.1", seen
        );
        MatcherAssert.assertThat(
            "a private repository still asks for credentials",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "and the request never reaches the slice",
            seen.get(),
            new IsNull<>()
        );
    }

    @Test
    void readLikeRuleDoesNotCoverOtherRequests() {
        for (final String request : List.of(
            "POST /other HTTP/1.1", "PUT /audit HTTP/1.1", "DELETE /audit HTTP/1.1"
        )) {
            final AtomicReference<Headers> seen = new AtomicReference<>();
            MatcherAssert.assertThat(
                request + " is no read: anonymous_read does not grant it",
                AnonymousAccessSliceTest.readLike(
                    AnonymousAccessSlice.Policy.proxyDefault(), request, seen
                ).status().code(),
                new IsEqual<>(401)
            );
        }
    }

    private static Response readLike(
        final AnonymousAccessSlice.Policy policy, final String request,
        final AtomicReference<Headers> seen
    ) {
        return new AnonymousAccessSlice(
            (line, hdrs, body) -> {
                seen.set(hdrs);
                return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
            },
            policy, "test-repo", (line, hdrs) -> false, (line, hdrs) -> false,
            new RtRule.All(MethodRule.POST, new RtRule.ByPath("/audit"))
        ).response(RequestLine.from(request), new Headers(), Content.EMPTY).join();
    }

    @Test
    void ungrantedRequestPassesWithoutGrant() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.ungranted(
            AnonymousAccessSlice.Policy.proxyDefault(), "GET /v2/ HTTP/1.1",
            new Headers()
                .add(AnonymousAccessSlice.GRANT, "the-group")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"),
            seen
        );
        MatcherAssert.assertThat(
            "a read the flag allows still reaches the slice",
            res.status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "without a grant, so the slice below asks for credentials",
            seen.get().find(AnonymousAccessSlice.GRANT).isEmpty(),
            new IsEqual<>(true)
        );
    }

    @Test
    void ungrantedMemberCallKeepsOwnPolicy() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.ungranted(
            AnonymousAccessSlice.Policy.hostedDefault(), "GET /v2/ HTTP/1.1",
            new Headers()
                .add(AnonymousAccessSlice.GRANT, "the-group")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"),
            seen
        );
        MatcherAssert.assertThat(
            "a group's grant does not pass a request that is never granted",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the request never reaches the slice",
            seen.get(),
            new IsNull<>()
        );
    }

    @Test
    void otherReadsStillGrantedWithUngrantedRule() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        AnonymousAccessSliceTest.ungranted(
            AnonymousAccessSlice.Policy.proxyDefault(),
            "GET /v2/app/manifests/1.0 HTTP/1.1", new Headers(), seen
        );
        MatcherAssert.assertThat(
            seen.get().values(AnonymousAccessSlice.GRANT),
            new IsEqual<>(List.of("test-repo"))
        );
    }

    @Test
    void grantStampedWhenAnonymousWriteAllowed() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        AnonymousAccessSliceTest.capture(
            new AnonymousAccessSlice.Policy(false, true), "PUT /a.jar HTTP/1.1",
            new Headers(), seen
        );
        MatcherAssert.assertThat(
            seen.get().values(AnonymousAccessSlice.GRANT),
            new IsEqual<>(List.of("test-repo"))
        );
    }

    @Test
    void noGrantWhenAuthorizationPresent() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        AnonymousAccessSliceTest.capture(
            AnonymousAccessSlice.Policy.proxyDefault(), "GET /a.jar HTTP/1.1",
            new Headers()
                .add("Authorization", "Basic YWxpY2U6d3Jvbmc=")
                .add("x-pantera-anonymous", "other-repo"),
            seen
        );
        MatcherAssert.assertThat(
            "a request with credentials carries no grant, not even one it came with",
            seen.get().find(AnonymousAccessSlice.GRANT).isEmpty(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the credentials themselves are passed on for validation",
            seen.get().find("Authorization").size(),
            new IsEqual<>(1)
        );
    }

    @Test
    void internalGrantPassesPrivateMemberRead() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.capture(
            AnonymousAccessSlice.Policy.hostedDefault(), "GET /a.jar HTTP/1.1",
            new Headers()
                .add(AnonymousAccessSlice.GRANT, "the-group")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"),
            seen
        );
        MatcherAssert.assertThat(
            "a group's member read with the group's grant passes a private member",
            res.status().code(),
            new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the grant still names the group that gave it",
            seen.get().values(AnonymousAccessSlice.GRANT),
            new IsEqual<>(List.of("the-group"))
        );
    }

    @Test
    void grantWithoutInternalDoesNotPassPrivateRepo() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.capture(
            AnonymousAccessSlice.Policy.hostedDefault(), "GET /a.jar HTTP/1.1",
            new Headers().add(AnonymousAccessSlice.GRANT, "the-group"),
            seen
        );
        MatcherAssert.assertThat(
            "a grant that is not on a group's member call is not honoured",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the request never reaches the slice",
            seen.get(),
            new IsNull<>()
        );
    }

    @Test
    void internalGrantDoesNotPassPrivateWrite() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Response res = AnonymousAccessSliceTest.capture(
            AnonymousAccessSlice.Policy.hostedDefault(), "PUT /a.jar HTTP/1.1",
            new Headers()
                .add(AnonymousAccessSlice.GRANT, "the-group")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"),
            seen
        );
        MatcherAssert.assertThat(
            "a group's grant covers reads only",
            res.status().code(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the write never reaches the slice",
            seen.get(),
            new IsNull<>()
        );
    }

    @Test
    void grantedOnlyWithoutAuthorization() {
        MatcherAssert.assertThat(
            "a grant on a request with credentials counts for nothing",
            AnonymousAccessSlice.granted(
                RequestLine.from("GET /a.jar HTTP/1.1"),
                new Headers()
                    .add(AnonymousAccessSlice.GRANT, "test-repo")
                    .add("authorization", "Bearer x")
            ),
            new IsEqual<>(false)
        );
    }

    @Test
    void grantedNeverForDelete() {
        MatcherAssert.assertThat(
            "a grant never covers a delete",
            AnonymousAccessSlice.granted(
                RequestLine.from("DELETE /a.jar HTTP/1.1"),
                new Headers().add(AnonymousAccessSlice.GRANT, "test-repo")
            ),
            new IsEqual<>(false)
        );
    }

    /**
     * Serve through a gate that never grants {@code GET /v2/}.
     * @param policy Policy
     * @param requestLine Request line
     * @param headers Request headers
     * @param seen Headers the inner slice was called with
     * @return Response
     */
    private static Response ungranted(
        final AnonymousAccessSlice.Policy policy,
        final String requestLine,
        final Headers headers,
        final AtomicReference<Headers> seen
    ) {
        final Slice inner = (line, hdrs, body) -> {
            seen.set(hdrs);
            return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
        };
        return new AnonymousAccessSlice(
            inner, policy, "test-repo", (line, hdrs) -> false,
            new RtRule.All(MethodRule.GET, new RtRule.ByPath("^/v2/?$"))
        ).response(RequestLine.from(requestLine), headers, Content.EMPTY).join();
    }

    private static Response capture(
        final AnonymousAccessSlice.Policy policy,
        final String requestLine,
        final Headers headers,
        final AtomicReference<Headers> seen
    ) {
        final Slice inner = (line, hdrs, body) -> {
            seen.set(hdrs);
            return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
        };
        return new AnonymousAccessSlice(inner, policy, "test-repo")
            .response(RequestLine.from(requestLine), headers, Content.EMPTY)
            .join();
    }

    private static Response serve(
        final AnonymousAccessSlice.Policy policy,
        final String requestLine,
        final Headers headers
    ) {
        final Slice inner = (line, hdrs, body) ->
            CompletableFuture.completedFuture(ResponseBuilder.ok().build());
        return new AnonymousAccessSlice(inner, policy, "test-repo")
            .response(RequestLine.from(requestLine), headers, Content.EMPTY)
            .join();
    }
}
