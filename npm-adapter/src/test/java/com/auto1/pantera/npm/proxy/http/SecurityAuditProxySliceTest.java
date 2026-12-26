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
package com.auto1.pantera.npm.proxy.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.security.AnonymousAccessSlice;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link SecurityAuditProxySlice}: the request headers it forwards
 * to the upstream registry.
 */
final class SecurityAuditProxySliceTest {

    @Test
    void doesNotForwardPanteraInternalHeaders() {
        final AtomicReference<Headers> seen = new AtomicReference<>();
        final Slice remote = (line, headers, body) -> {
            seen.set(headers);
            return CompletableFuture.completedFuture(ResponseBuilder.ok().jsonBody("{}").build());
        };
        new SecurityAuditProxySlice(remote, "npm-proxy").response(
            new RequestLine(RqMethod.POST, "/npm-proxy/-/npm/v1/security/advisories/bulk"),
            new Headers()
                .add(AnonymousAccessSlice.GRANT, "npm-proxy")
                .add(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true")
                .add("X-Pantera-Ctx-Trace-Id", "abc")
                .add("Content-Type", "application/json"),
            new Content.From("{}".getBytes(StandardCharsets.UTF_8))
        ).join();
        MatcherAssert.assertThat(
            "no internal X-Pantera-* request header reaches the upstream",
            seen.get().stream()
                .filter(hdr -> hdr.getKey().toLowerCase(Locale.ROOT).startsWith("x-pantera-"))
                .count(),
            new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "client headers the upstream needs are still forwarded",
            seen.get().values("Content-Type"),
            new IsEqual<>(List.of("application/json"))
        );
    }
}
