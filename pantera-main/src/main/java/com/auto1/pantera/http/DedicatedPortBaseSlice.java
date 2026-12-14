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
package com.auto1.pantera.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.settings.repo.RepoConfig;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stamps the client-facing base of a repository served on its dedicated port
 * below a first path segment, which the port trims ({@code /<repo>/...}).
 *
 * <p>On the main port {@link SliceByPath} stamps {@link ClientBaseUrl#HEADER};
 * a dedicated port bypasses it, so without this slice the adapters fell back
 * to the request origin and linked {@code http://host:port/<path>} without
 * the segment, which the port then trimmed off the next request (an npm
 * {@code dist.tarball}). As on the main port, a configured {@code url:} wins
 * over the derived base. The dedicated-port listener scrubs any inbound copy
 * of the header first ({@link InternalHeaderScrubSlice}).</p>
 *
 * <p>The derived base is the origin the request was served on ({@link
 * ClientBaseUrl#served(String)}), never the canonical {@code
 * client_base_url}: that names the main port, and the main port does not
 * serve a repository that has its own port.</p>
 *
 * @since 2.2.21
 */
public final class DedicatedPortBaseSlice implements Slice {

    /**
     * First path segment and the rest.
     */
    private static final Pattern FIRST = Pattern.compile("^(/[^/]+)(/.*)?$");

    /**
     * Wrapped slice.
     */
    private final Slice origin;

    /**
     * Configured base of the repository, if any.
     */
    private final Optional<String> configured;

    /**
     * Ctor.
     *
     * @param origin Slice that trims the first path segment
     * @param cfg Repository config
     */
    public DedicatedPortBaseSlice(final Slice origin, final RepoConfig cfg) {
        this(origin, cfg.urlOpt().or(() -> SliceByPath.legacyComposerUrl(cfg)));
    }

    /**
     * Ctor.
     *
     * @param origin Slice that trims the first path segment
     * @param configured Configured base of the repository, if any
     */
    DedicatedPortBaseSlice(final Slice origin, final Optional<String> configured) {
        this.origin = origin;
        this.configured = configured;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final ClientBaseUrl client = new ClientBaseUrl(headers);
        final Headers stamped;
        if (client.stamped().isPresent()) {
            stamped = headers;
        } else {
            final Matcher first = DedicatedPortBaseSlice.FIRST.matcher(line.uri().getPath());
            final Optional<String> base = this.configured.or(
                () -> {
                    final Optional<String> derived;
                    if (first.matches()) {
                        derived = Optional.of(client.served(first.group(1)));
                    } else {
                        derived = Optional.empty();
                    }
                    return derived;
                }
            );
            if (base.isPresent()) {
                stamped = headers.copy().add(new Header(ClientBaseUrl.HEADER, base.get()));
            } else {
                stamped = headers;
            }
        }
        return this.origin.response(line, stamped, body);
    }
}
