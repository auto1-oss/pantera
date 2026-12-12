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
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Accept;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rt.RtRule;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * Plain-text listing of a storage directory, for a request whose path ends
 * with a slash and whose client did not ask for HTML. The keys under the
 * path are written one per line, as {@code text/plain}.
 *
 * <p>A browser navigation lists a {@code text/html} media range (for example
 * {@code text/html,application/xhtml+xml,...;q=0.9}). Such a request is not
 * answered here: the slice gives a 404 so that a wrapping browse slice can
 * render its HTML index. A path that is not a directory gets a 404 too.</p>
 *
 * <p>It depends on the storage only: nothing is fetched from anywhere else.</p>
 *
 * @since 2.2.21
 */
public final class PlainDirectorySlice implements Slice {

    /**
     * Mime type of the listing.
     */
    private static final String PLAIN_TEXT = "text/plain";

    /**
     * Mime type of a browser's navigation.
     */
    private static final String HTML_TEXT = "text/html";

    /**
     * Storage to list.
     */
    private final Storage storage;

    /**
     * Ctor.
     * @param storage Storage to list
     */
    public PlainDirectorySlice(final Storage storage) {
        this.storage = storage;
    }

    /**
     * Whether a request is a directory request of a client that did not ask
     * for HTML.
     * @param line Request line
     * @param headers Request headers
     * @return True when the path ends with a slash and no {@code Accept}
     *  media range is {@code text/html}
     */
    public static boolean applies(final RequestLine line, final Headers headers) {
        return line.uri().getPath().endsWith("/")
            && headers.stream()
                .filter(hdr -> Accept.NAME.equalsIgnoreCase(hdr.getKey()))
                .flatMap(hdr -> Arrays.stream(hdr.getValue().split(",")))
                .noneMatch(
                    range -> range.trim().toLowerCase(Locale.ROOT)
                        .startsWith(PlainDirectorySlice.HTML_TEXT)
                );
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        if (!PlainDirectorySlice.applies(line, headers)) {
            return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        return this.storage.list(new KeyFromPath(line.uri().getPath())).thenApply(
            keys -> ResponseBuilder.ok()
                .header(ContentType.mime(PlainDirectorySlice.PLAIN_TEXT))
                .body(
                    ListingFormat.Standard.TEXT.apply(keys).getBytes(StandardCharsets.UTF_8)
                )
                .build()
        );
    }

    /**
     * Route rule: matches what {@link PlainDirectorySlice#applies} accepts.
     *
     * @since 2.2.21
     */
    public static final class Rule implements RtRule {

        @Override
        public boolean apply(final RequestLine line, final Headers headers) {
            return PlainDirectorySlice.applies(line, headers);
        }
    }
}
