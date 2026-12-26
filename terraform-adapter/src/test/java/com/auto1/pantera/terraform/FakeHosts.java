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
package com.auto1.pantera.terraform;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * HTTP clients of a test: one slice per host, every request recorded. A host
 * without a slice answers 404.
 *
 * @since 2.2.21
 */
final class FakeHosts implements ClientSlices {

    /**
     * Slices by host.
     */
    private final Map<String, Slice> hosts = new ConcurrentHashMap<>();

    /**
     * Requests made: {@code <scheme>://<host><path and query>}.
     */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    /**
     * Headers of the requests made, in the order of {@link #asked}.
     */
    private final List<Headers> sent = new CopyOnWriteArrayList<>();

    /**
     * Methods of the requests made, in the order of {@link #asked}.
     */
    private final List<String> methods = new CopyOnWriteArrayList<>();

    /**
     * Serve a host.
     *
     * @param host Host
     * @param slice What it answers
     * @return This
     */
    FakeHosts serve(final String host, final Slice slice) {
        this.hosts.put(host, slice);
        return this;
    }

    /**
     * Requests made.
     *
     * @return URLs asked, in order
     */
    List<String> asked() {
        return this.asked;
    }

    /**
     * Methods of the requests made.
     *
     * @return Methods, in order
     */
    List<String> methods() {
        return this.methods;
    }

    /**
     * Headers of the requests made.
     *
     * @return Headers, in order
     */
    List<Headers> sent() {
        return this.sent;
    }

    /**
     * How many requests went to a URL.
     *
     * @param url URL
     * @return Count
     */
    long count(final String url) {
        return this.asked.stream().filter(url::equals).count();
    }

    @Override
    public Slice http(final String host) {
        return this.slice("http", host);
    }

    @Override
    public Slice http(final String host, final int port) {
        return this.slice("http", host);
    }

    @Override
    public Slice https(final String host) {
        return this.slice("https", host);
    }

    @Override
    public Slice https(final String host, final int port) {
        return this.slice("https", host);
    }

    private Slice slice(final String scheme, final String host) {
        return (line, headers, body) -> {
            final String query = line.uri().getRawQuery();
            this.asked.add(
                scheme + "://" + host + line.uri().getRawPath()
                    + (query == null ? "" : "?" + query)
            );
            this.sent.add(headers);
            this.methods.add(line.method().value());
            final Slice target = this.hosts.get(host);
            final CompletableFuture<com.auto1.pantera.http.Response> res;
            if (target == null) {
                res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
            } else {
                res = target.response(line, headers, body);
            }
            return res;
        };
    }
}
