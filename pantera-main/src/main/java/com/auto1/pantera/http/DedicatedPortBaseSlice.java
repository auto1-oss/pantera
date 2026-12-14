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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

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
 * serve a repository that has its own port. As that base embeds {@code
 * Host}, and the forwarded headers when they are trusted, the answer varies
 * on them ({@link ClientBaseUrl#servedVaryHeaderValue()}).</p>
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
        final Matcher first = DedicatedPortBaseSlice.FIRST.matcher(line.uri().getPath());
        final CompletableFuture<Response> result;
        if (client.stamped().isPresent()) {
            result = this.origin.response(line, headers, body);
        } else if (this.configured.isPresent()) {
            result = this.origin.response(
                line, DedicatedPortBaseSlice.stamp(headers, this.configured.get()), body
            );
        } else if (first.matches()) {
            // The derived base embeds Host (and the trusted forwarded
            // headers), so the answer varies on them even while the
            // canonical base of the main port is set.
            final String fields = client.servedVaryHeaderValue();
            result = this.origin.response(
                line, DedicatedPortBaseSlice.stamp(headers, client.served(first.group(1))), body
            ).thenApply(rsp -> DedicatedPortBaseSlice.varying(rsp, fields));
        } else {
            result = this.origin.response(line, headers, body);
        }
        return result;
    }

    /**
     * Request headers with the client-facing base stamped.
     *
     * @param headers Request headers
     * @param base Client-facing base
     * @return Headers
     */
    private static Headers stamp(final Headers headers, final String base) {
        return headers.copy().add(new Header(ClientBaseUrl.HEADER, base));
    }

    /**
     * A response that also varies on the given fields. Fields it already
     * varies on are not repeated, and {@code Vary: *} is left as it is.
     *
     * @param rsp Response
     * @param fields Comma-separated field names
     * @return Response
     */
    static Response varying(final Response rsp, final String fields) {
        final List<String> present = rsp.headers().values("Vary").stream()
            .flatMap(value -> Arrays.stream(value.split(",")))
            .map(String::trim)
            .filter(name -> !name.isEmpty())
            .toList();
        final List<String> merged = new ArrayList<>(present);
        for (final String field : fields.split(",")) {
            final String name = field.trim();
            if (!name.isEmpty() && merged.stream().noneMatch(name::equalsIgnoreCase)) {
                merged.add(name);
            }
        }
        final Response result;
        if (present.contains("*") || merged.size() == present.size()) {
            result = rsp;
        } else {
            final Headers hdrs = new Headers(
                rsp.headers().stream()
                    .filter(hdr -> !"Vary".equalsIgnoreCase(hdr.getKey()))
                    .collect(Collectors.toCollection(ArrayList::new))
            );
            hdrs.add("Vary", String.join(", ", merged));
            result = new Response(rsp.status(), hdrs, rsp.body());
        }
        return result;
    }
}
