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
package com.auto1.pantera.group;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.security.AnonymousAccessSlice;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * A group's call of a member carries the group's own anonymous grant, never
 * one it was handed.
 *
 * @since 2.2.21
 */
final class MemberCallSliceTest {

    /**
     * Group name.
     */
    private static final String GROUP = "grp";

    @Test
    void flaggedGroupStampsGrantOnRead() {
        final Headers seen = MemberCallSliceTest.call(
            true, RqMethod.GET, Headers.EMPTY
        );
        MatcherAssert.assertThat(
            "the member sees the group's grant",
            seen.values(AnonymousAccessSlice.GRANT), new IsEqual<>(java.util.List.of(GROUP))
        );
        MatcherAssert.assertThat(
            "and the internal mark",
            seen.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty(), new IsEqual<>(false)
        );
    }

    @Test
    void unflaggedGroupRemovesIncomingGrant() {
        final Headers seen = MemberCallSliceTest.call(
            false, RqMethod.GET, Headers.from(AnonymousAccessSlice.GRANT, "other")
        );
        MatcherAssert.assertThat(
            "the group's flag decides: a grant it was handed is removed",
            seen.find(AnonymousAccessSlice.GRANT).isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the internal mark stays",
            seen.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty(), new IsEqual<>(false)
        );
    }

    @Test
    void credentialsGetNoGrant() {
        final Headers seen = MemberCallSliceTest.call(
            true, RqMethod.GET,
            Headers.from("Authorization", "Basic YTpi").copy()
                .add(AnonymousAccessSlice.GRANT, "other")
        );
        MatcherAssert.assertThat(
            "a request with credentials never carries a grant",
            seen.find(AnonymousAccessSlice.GRANT).isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the credentials are passed on",
            seen.find("Authorization").isEmpty(), new IsEqual<>(false)
        );
    }

    @Test
    void writeAndDeleteGetNoGrant() {
        for (final RqMethod method : new RqMethod[]{RqMethod.PUT, RqMethod.POST, RqMethod.DELETE}) {
            MatcherAssert.assertThat(
                method + " through a flagged group carries no grant",
                MemberCallSliceTest.call(
                    true, method, Headers.from(AnonymousAccessSlice.GRANT, "other")
                )
                    .find(AnonymousAccessSlice.GRANT).isEmpty(),
                new IsEqual<>(true)
            );
        }
    }

    @Test
    void readLikePostThroughFlaggedGroupGetsGrant() {
        final java.util.concurrent.atomic.AtomicReference<Headers> seen =
            new java.util.concurrent.atomic.AtomicReference<>();
        final com.auto1.pantera.http.rt.RtRule audit = new com.auto1.pantera.http.rt.RtRule.All(
            com.auto1.pantera.http.rt.MethodRule.POST,
            new com.auto1.pantera.http.rt.RtRule.ByPath("/audit")
        );
        for (final boolean flagged : new boolean[]{true, false}) {
            new MemberCallSlice(
                (line, hdrs, body) -> {
                    seen.set(hdrs);
                    return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
                },
                new AnonymousAccessSlice.Policy(flagged, false), MemberCallSliceTest.GROUP, audit
            ).response(new RequestLine(RqMethod.POST, "/audit"), Headers.EMPTY, Content.EMPTY)
                .join();
            MatcherAssert.assertThat(
                "a read-like POST carries the grant exactly when the group is flagged",
                seen.get().find(AnonymousAccessSlice.GRANT).isEmpty(), new IsEqual<>(!flagged)
            );
        }
        new MemberCallSlice(
            (line, hdrs, body) -> {
                seen.set(hdrs);
                return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
            },
            new AnonymousAccessSlice.Policy(true, false), MemberCallSliceTest.GROUP, audit
        ).response(new RequestLine(RqMethod.POST, "/other"), Headers.EMPTY, Content.EMPTY).join();
        MatcherAssert.assertThat(
            "another POST carries none",
            seen.get().find(AnonymousAccessSlice.GRANT).isEmpty(), new IsEqual<>(true)
        );
    }

    private static Headers call(
        final boolean flagged, final RqMethod method, final Headers headers
    ) {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        new MemberCallSlice(
            (line, hdrs, body) -> {
                seen.set(hdrs);
                return CompletableFuture.completedFuture(ResponseBuilder.ok().build());
            },
            new AnonymousAccessSlice.Policy(flagged, false), MemberCallSliceTest.GROUP
        ).response(new RequestLine(method, "/x"), headers, Content.EMPTY).join();
        return seen.get();
    }
}
