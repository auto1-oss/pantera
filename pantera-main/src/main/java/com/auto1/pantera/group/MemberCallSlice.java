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
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.rt.RtRule;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.auto1.pantera.security.AnonymousAccessSlice;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * A member repository as a group calls it. Every request carries
 * {@link EcsLoggingSlice#INTERNAL_ROUTING_HEADER}, so the member does not
 * count it as a client's request. A read without {@code Authorization} also
 * carries {@link AnonymousAccessSlice#GRANT} naming the group when the
 * group's own policy allows anonymous reads, so the member serves it without
 * its own flag: the group decides for reads through it. Any other request
 * carries no grant, and a grant the request arrived with is removed, so only
 * the group's own flag can open a member. {@code RepositorySlices} hands every
 * group its members through this slice, whichever group path calls them.
 *
 * @since 2.2.20
 */
public final class MemberCallSlice implements Slice {

    /**
     * Methods that read.
     */
    private static final Set<String> READS = Set.of(
        RqMethod.GET.value(), RqMethod.HEAD.value(), RqMethod.OPTIONS.value()
    );

    /**
     * Member repository slice.
     */
    private final Slice origin;

    /**
     * The group's anonymous-access policy.
     */
    private final AnonymousAccessSlice.Policy group;

    /**
     * The group's name.
     */
    private final String name;

    /**
     * Requests that read although their method is not a read (the group's
     * {@code npm audit}).
     */
    private final RtRule readLike;

    /**
     * Ctor.
     * @param origin Member repository slice
     * @param group The calling group's anonymous-access policy
     * @param name The calling group's name
     */
    public MemberCallSlice(
        final Slice origin, final AnonymousAccessSlice.Policy group, final String name
    ) {
        this(origin, group, name, (line, headers) -> false);
    }

    /**
     * Ctor.
     * @param origin Member repository slice
     * @param group The calling group's anonymous-access policy
     * @param name The calling group's name
     * @param readLike Requests treated as reads whatever their method; the
     *     same rule the members' gate uses ({@code AnonymousAccessSlice})
     */
    public MemberCallSlice(
        final Slice origin, final AnonymousAccessSlice.Policy group, final String name,
        final RtRule readLike
    ) {
        this.origin = origin;
        this.group = group;
        this.name = name;
        this.readLike = readLike;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final List<Header> kept = new ArrayList<>();
        boolean internal = false;
        boolean credentials = false;
        for (final Header header : headers) {
            if (AnonymousAccessSlice.GRANT.equalsIgnoreCase(header.getKey())) {
                continue;
            }
            internal |= EcsLoggingSlice.INTERNAL_ROUTING_HEADER.equalsIgnoreCase(header.getKey());
            credentials |= Authorization.NAME.equalsIgnoreCase(header.getKey());
            kept.add(header);
        }
        if (!internal) {
            kept.add(new Header(EcsLoggingSlice.INTERNAL_ROUTING_HEADER, "true"));
        }
        if (!credentials && this.group.anonymousRead()
            && (MemberCallSlice.READS.contains(line.method().value())
            || line.method() != RqMethod.DELETE && this.readLike.apply(line, headers))) {
            kept.add(new Header(AnonymousAccessSlice.GRANT, this.name));
        }
        return this.origin.response(line, new Headers(kept), body);
    }
}
