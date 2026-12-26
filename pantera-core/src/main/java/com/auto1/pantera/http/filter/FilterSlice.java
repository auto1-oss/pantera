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
package com.auto1.pantera.http.filter;

import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.ResponseBuilder;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Slice that filters content of repository.
 */
public class FilterSlice implements Slice {

    private final Slice origin;

    /**
     * Filter engine.
     */
    private final Filters filters;

    /**
     * @param origin Origin slice
     * @param yaml Yaml mapping to read filters from
     */
    public FilterSlice(final Slice origin, final YamlMapping yaml) {
        this(
            origin,
            Optional.of(yaml.yamlMapping("filters"))
                .map(Filters::new)
                .get()
        );
    }

    /**
     * @param origin Origin slice
     * @param filters Filters
     */
    public FilterSlice(final Slice origin, final Filters filters) {
        this.origin = origin;
        this.filters = Objects.requireNonNull(filters);
    }

    @Override
    public final CompletableFuture<Response> response(
        RequestLine line, Headers headers, Content body
    ) {
        if (this.filters.allowed(line, headers)) {
            return this.origin.response(line, headers, body);
        }
        // Drain the request body to prevent a Vert.x request leak. Drained, not
        // buffered: the repository's credential check has not run yet, and
        // buffering would size its buffer from the declared Content-Length.
        return body.discard().thenApply(ignored ->
            ResponseBuilder.forbidden().build()
        );
    }
}
