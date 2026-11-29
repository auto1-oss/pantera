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
package com.auto1.pantera.http.client.auth;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.client.FakeClientSlices;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.WwwAuthenticate;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests for {@link AuthClientSlice}.
 *
 * @since 0.3
 */
final class AuthClientSliceTest {

    @Test
    void answersTheUpstreamRefusalWhenTheTokenServiceDenies() {
        final AtomicInteger asked = new AtomicInteger();
        final Response response = new AuthClientSlice(
            (line, headers, body) -> {
                asked.incrementAndGet();
                return ResponseBuilder.unauthorized()
                    .header(
                        new WwwAuthenticate(
                            "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\","
                                + "scope=\"repository:acme/missing:pull\""
                        )
                    )
                    .completedFuture();
            },
            new GenericAuthenticator(
                new FakeClientSlices(
                    (line, headers, body) -> CompletableFuture.completedFuture(
                        ResponseBuilder.forbidden().jsonBody(
                            "{\"errors\":[{\"code\":\"DENIED\","
                                + "\"message\":\"requested access to the resource is denied\"}]}"
                        ).build()
                    )
                )
            )
        ).response(
            new RequestLine(RqMethod.GET, "/v2/acme/missing/manifests/latest"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            "the upstream's own 401 is the answer",
            response.status(),
            new IsEqual<>(RsStatus.UNAUTHORIZED)
        );
        MatcherAssert.assertThat(
            "the request is not sent again without a token",
            asked.get(),
            new IsEqual<>(1)
        );
    }

    @Test
    void keepsAFailureOfTheTokenRequestThatIsNoRefusal() {
        final AtomicInteger calls = new AtomicInteger();
        final CompletableFuture<Response> answer = new AuthClientSlice(
            (line, headers, body) -> ResponseBuilder.unauthorized().completedFuture(),
            headers -> {
                final CompletableFuture<Headers> res;
                if (calls.getAndIncrement() == 0) {
                    res = CompletableFuture.completedFuture(Headers.EMPTY);
                } else {
                    res = CompletableFuture.failedFuture(
                        new IllegalStateException("token endpoint unreachable")
                    );
                }
                return res;
            }
        ).response(
            new RequestLine(RqMethod.GET, "/v2/acme/app/manifests/latest"),
            Headers.EMPTY,
            Content.EMPTY
        );
        final CompletionException failure = Assertions.assertThrows(
            CompletionException.class, answer::join
        );
        MatcherAssert.assertThat(
            failure.getCause(),
            new IsInstanceOf(IllegalStateException.class)
        );
    }

    @Test
    void shouldAuthenticateFirstRequestWithEmptyHeadersFirst() {
        final FakeAuthenticator fake = new FakeAuthenticator(Headers.EMPTY);
        new AuthClientSlice(
            (line, headers, body) -> ResponseBuilder.ok().completedFuture(), fake
        ).response(
            new RequestLine(RqMethod.GET, "/"),
            Headers.from("X-Header", "The Value"),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            fake.capture(0),
            new IsEqual<>(Headers.EMPTY)
        );
    }

    @Test
    void shouldAuthenticateOnceIfNotUnauthorized() {
        final AtomicReference<Headers> capture = new AtomicReference<>();
        final Header original = new Header("Original", "Value");
        final Authorization.Basic auth = new Authorization.Basic("me", "pass");
        new AuthClientSlice(
            (line, headers, body) -> {
                Headers aa = headers.copy();
                capture.set(aa);
                return ResponseBuilder.ok().completedFuture();
            },
            new FakeAuthenticator(Headers.from(auth))
        ).response(
            new RequestLine(RqMethod.GET, "/resource"),
            Headers.from(original),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            capture.get(),
            Matchers.containsInAnyOrder(original, auth)
        );
    }

    @Test
    void shouldAuthenticateWithHeadersIfUnauthorized() {
        final Header rsheader = new Header("Abc", "Def");
        final FakeAuthenticator fake = new FakeAuthenticator(Headers.EMPTY, Headers.EMPTY);
        new AuthClientSlice(
            (line, headers, body) ->
                ResponseBuilder.unauthorized().header(rsheader).completedFuture(), fake
        ).response(
            new RequestLine(RqMethod.GET, "/foo/bar"),
            Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            fake.capture(1),
            Matchers.containsInAnyOrder(rsheader)
        );
    }

    @Test
    void shouldAuthenticateOnceIfUnauthorizedButAnonymous() {
        final AtomicInteger capture = new AtomicInteger();
        new AuthClientSlice(
            (line, headers, body) -> {
                capture.incrementAndGet();
                return ResponseBuilder.unauthorized().completedFuture();
            },
            Authenticator.ANONYMOUS
        ).response(
            new RequestLine(RqMethod.GET, "/secret/resource"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            capture.get(),
            new IsEqual<>(1)
        );
    }

    @Test
    void shouldAuthenticateTwiceIfNotUnauthorized() {
        final AtomicReference<Headers> capture = new AtomicReference<>();
        final Header original = new Header("RequestHeader", "Original Value");
        final Authorization.Basic auth = new Authorization.Basic("user", "password");
        new AuthClientSlice(
            (line, headers, body) -> {
                capture.set(headers);
                return ResponseBuilder.unauthorized().completedFuture();
            },
            new FakeAuthenticator(Headers.EMPTY, Headers.from(auth))
        ).response(
            new RequestLine(RqMethod.GET, "/top/secret"),
            Headers.from(original),
            Content.EMPTY
        ).join();
        MatcherAssert.assertThat(
            capture.get(),
            Matchers.containsInAnyOrder(original, auth)
        );
    }

    @Test
    void shouldPassRequestForBothAttempts() {
        final Headers auth = Headers.from("some", "header");
        final byte[] request = "request".getBytes();
        final AtomicReference<List<byte[]>> capture = new AtomicReference<>(new ArrayList<>(0));
        new AuthClientSlice(
            (line, headers, body) ->
                new Content.From(body).asBytesFuture().thenApply(
                    bytes -> {
                        capture.get().add(bytes);
                        return ResponseBuilder.unauthorized().build();
                    }
            ),
            new FakeAuthenticator(auth, auth)
        ).response(
            new RequestLine(RqMethod.GET, "/api"),
            Headers.EMPTY,
            new Content.OneTime(new Content.From(request))
        ).join();
        MatcherAssert.assertThat(
            "Body sent in first request",
            capture.get().get(0),
            new IsEqual<>(request)
        );
        MatcherAssert.assertThat(
            "Body sent in second request",
            capture.get().get(1),
            new IsEqual<>(request)
        );
    }

    /**
     * Fake authenticator providing specified results
     * and capturing `authenticate()` method arguments.
     *
     * @since 0.3
     */
    private static final class FakeAuthenticator implements Authenticator {

        /**
         * Results `authenticate()` method should return by number of invocation.
         */
        private final List<Headers> results;

        /**
         * Captured `authenticate()` method arguments by number of invocation..
         */
        private final AtomicReference<List<Headers>> captures;

        private FakeAuthenticator(final Headers... results) {
            this(Arrays.asList(results));
        }

        private FakeAuthenticator(final List<Headers> results) {
            this.results = results;
            this.captures = new AtomicReference<>(Collections.emptyList());
        }

        public Headers capture(final int index) {
            return this.captures.get().get(index);
        }

        @Override
        public CompletionStage<Headers> authenticate(final Headers headers) {
            final List<Headers> prev = this.captures.get();
            final List<Headers> updated = new ArrayList<>(prev);
            updated.add(headers);
            this.captures.set(updated);
            return CompletableFuture.completedFuture(this.results.get(prev.size()));
        }
    }
}
