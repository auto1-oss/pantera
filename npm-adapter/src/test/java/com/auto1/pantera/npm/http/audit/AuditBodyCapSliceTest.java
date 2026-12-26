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
package com.auto1.pantera.npm.http.audit;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;

/**
 * Test for {@link AuditBodyCapSlice}.
 *
 * @since 2.2.21
 */
final class AuditBodyCapSliceTest {

    /**
     * Audit request line.
     */
    private static final RequestLine LINE = new RequestLine(
        RqMethod.POST, "/npm-proxy/-/npm/v1/security/advisories/bulk"
    );

    /**
     * The answer to a body over the cap.
     */
    private static final String TOO_LARGE = "{\"error\":\"audit request body is too large\"}";

    @Test
    void refusesADeclaredBodyOverTheCapWithoutReadingIt() throws Exception {
        final AtomicBoolean subscribed = new AtomicBoolean();
        final AtomicBoolean called = new AtomicBoolean();
        final String slot = RequestReasons.instance().open();
        final Response response = new AuditBodyCapSlice(
            (line, headers, body) -> {
                called.set(true);
                return ResponseBuilder.ok().completedFuture();
            },
            () -> 1024L,
            "npm-proxy"
        ).response(
            AuditBodyCapSliceTest.LINE,
            Headers.from(RequestReasons.SLOT_HEADER, slot),
            new Content() {
                @Override
                public Optional<Long> size() {
                    return Optional.of(1025L);
                }

                @Override
                public void subscribe(final Subscriber<? super ByteBuffer> subscriber) {
                    subscribed.set(true);
                }
            }
        ).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "a declared body over the cap is answered 413",
            response.status().code(), new IsEqual<>(413)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(AuditBodyCapSliceTest.TOO_LARGE)
        );
        MatcherAssert.assertThat(
            "the body is not read", subscribed.get(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the audit is not asked", called.get(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the access record names the audit cap",
            RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.of("audit_body_too_large"))
        );
    }

    @Test
    void cancelsAStreamedBodyOnceItCrossesTheCap() throws Exception {
        final int chunks = 1024;
        final AtomicInteger pulled = new AtomicInteger();
        final String slot = RequestReasons.instance().open();
        final Response response = new AuditBodyCapSlice(
            AuditBodyCapSliceTest.reader(), () -> 64L * 1024, "npm-group"
        ).response(
            AuditBodyCapSliceTest.LINE,
            Headers.from(RequestReasons.SLOT_HEADER, slot),
            new Content.From(
                Flowable.range(0, chunks).map(
                    idx -> {
                        pulled.incrementAndGet();
                        return ByteBuffer.wrap(new byte[1024]);
                    }
                )
            )
        ).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "a streamed body over the cap is answered 413",
            response.status().code(), new IsEqual<>(413)
        );
        MatcherAssert.assertThat(
            "the answer says why",
            response.body().asString(), new IsEqual<>(AuditBodyCapSliceTest.TOO_LARGE)
        );
        MatcherAssert.assertThat(
            "the body is cancelled just past the cap", pulled.get(), new IsEqual<>(65)
        );
        MatcherAssert.assertThat(
            "the access record names the audit cap",
            RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.of("audit_body_too_large"))
        );
    }

    @Test
    void passesABodyUpToTheCap() throws Exception {
        final byte[] body = "{\"lodash\":[\"4.17.20\"]}".getBytes(StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            new AuditBodyCapSlice(AuditBodyCapSliceTest.reader(), () -> body.length, "npm-proxy")
                .response(AuditBodyCapSliceTest.LINE, Headers.EMPTY, new Content.From(body))
                .get(10, TimeUnit.SECONDS)
                .body().asBytes(),
            new IsEqual<>(body)
        );
    }

    @Test
    void readsTheCapOnEveryRequest() throws Exception {
        final AtomicLong cap = new AtomicLong(100L);
        final Slice slice = new AuditBodyCapSlice(
            AuditBodyCapSliceTest.reader(), cap::get, "npm-proxy"
        );
        MatcherAssert.assertThat(
            "a body within the cap is served",
            slice.response(
                AuditBodyCapSliceTest.LINE, Headers.EMPTY, new Content.From(new byte[50])
            ).get(10, TimeUnit.SECONDS).status().code(),
            new IsEqual<>(200)
        );
        cap.set(10L);
        MatcherAssert.assertThat(
            "the same body over a lowered cap is refused",
            slice.response(
                AuditBodyCapSliceTest.LINE, Headers.EMPTY, new Content.From(new byte[50])
            ).get(10, TimeUnit.SECONDS).status().code(),
            new IsEqual<>(413)
        );
    }

    @Test
    void passesOnAnyOtherFailure() {
        final ExecutionException error = Assertions.assertThrows(
            ExecutionException.class,
            () -> new AuditBodyCapSlice(
                (line, headers, body) -> CompletableFuture.failedFuture(
                    new IllegalStateException("remote gone")
                ),
                () -> 1024L,
                "npm-proxy"
            ).response(AuditBodyCapSliceTest.LINE, Headers.EMPTY, Content.EMPTY)
                .get(10, TimeUnit.SECONDS)
        );
        MatcherAssert.assertThat(
            error.getCause() instanceof CompletionException
                ? error.getCause().getCause() : error.getCause(),
            new IsInstanceOf(IllegalStateException.class)
        );
    }

    @Test
    void capIsNeverAboveTheRepositoryOrTheServerLimit() {
        final AtomicLong server = new AtomicLong(10L << 30);
        final LongSupplier own = AuditBodyCapSlice.cap(16L << 20, Optional.empty(), server::get);
        MatcherAssert.assertThat(
            "the configured cap, below both limits",
            own.getAsLong(), new IsEqual<>(16L << 20)
        );
        MatcherAssert.assertThat(
            "the repository's content-length-max when it is lower",
            AuditBodyCapSlice.cap(16L << 20, Optional.of(1L << 20), server::get).getAsLong(),
            new IsEqual<>(1L << 20)
        );
        server.set(2L << 20);
        MatcherAssert.assertThat(
            "the server's request limit when it is lower, read on every request",
            own.getAsLong(), new IsEqual<>(2L << 20)
        );
    }

    @Test
    void configuredCapIsTheVariableOrTheDefault() {
        MatcherAssert.assertThat(
            "unset: the default",
            AuditBodyCapSlice.configured(""), new IsEqual<>(16L << 20)
        );
        MatcherAssert.assertThat(
            "a whole number of bytes of at least 1 MiB",
            AuditBodyCapSlice.configured(" 33554432 "), new IsEqual<>(32L << 20)
        );
        MatcherAssert.assertThat(
            "below 1 MiB: the default",
            AuditBodyCapSlice.configured("16"), new IsEqual<>(16L << 20)
        );
        MatcherAssert.assertThat(
            "not a number: the default",
            AuditBodyCapSlice.configured("16MiB"), new IsEqual<>(16L << 20)
        );
    }

    /**
     * An audit that reads the body whole and answers it back.
     * @return Slice
     */
    private static Slice reader() {
        return (line, headers, body) -> body.asBytesFuture().thenApply(
            bytes -> ResponseBuilder.ok().body(bytes).build()
        );
    }
}
