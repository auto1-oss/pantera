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
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import java.util.concurrent.CompletableFuture;

/**
 * A member repository as a group calls it: every request carries
 * {@link EcsLoggingSlice#INTERNAL_ROUTING_HEADER}, so the member does not
 * count it as a client's request. {@code RepositorySlices} hands every group
 * its members through this slice, whichever group path calls them.
 *
 * @since 2.2.20
 */
public final class MemberCallSlice implements Slice {

    /**
     * Member repository slice.
     */
    private final Slice origin;

    /**
     * Ctor.
     * @param origin Member repository slice
     */
    public MemberCallSlice(final Slice origin) {
        this.origin = origin;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final Headers marked;
        if (headers.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty()) {
            marked = headers.copy().add(new Header(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"));
        } else {
            marked = headers;
        }
        return this.origin.response(line, marked, body);
    }
}
