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
package com.auto1.pantera.http.client;

import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.slice.EcsLoggingSlice;
import com.google.common.base.Strings;

import java.net.URI;

/**
 * Slices collection that provides client slices by host and port.
 */
public interface ClientSlices {

    /**
     * Request header that, with the value {@code true}, makes a client slice
     * hand a redirect back to its caller instead of following it, whatever
     * the client's {@code follow_redirects} setting says. The header itself
     * is never sent upstream, and the client-facing edge drops it from client
     * requests ({@code EcsLoggingSlice}). A caller that must check every hop
     * of a redirect (the host allowlist of a download) sends it and follows
     * the {@code Location} itself.
     */
    String NO_REDIRECTS = EcsLoggingSlice.NO_REDIRECTS_HEADER;

    /**
     * Create {@code Slice} form a URL string.
     * <p>The URL string can be just a host name, for example, `registry-1.docker.io`.
     * In that case, it will be used `https` schema and default port 443.
     *
     * @param url URL string.
     * @return Client slice sending HTTP requests to the specified url string.
     */
    default Slice from(String url) {
        URI uri = URI.create(url);
        if (Strings.isNullOrEmpty(uri.getHost())) {
            return this.https(url);
        }
        return "https".equals(uri.getScheme())
                ? this.https(uri.getHost(), uri.getPort())
                : this.http(uri.getHost(), uri.getPort());
    }

    /**
     * Create client slice sending HTTP requests to specified host on port 80.
     *
     * @param host Host name.
     * @return Client slice.
     */
    Slice http(String host);

    /**
     * Create client slice sending HTTP requests to specified host.
     *
     * @param host Host name.
     * @param port Target port.
     * @return Client slice.
     */
    Slice http(String host, int port);

    /**
     * Create client slice sending HTTPS requests to specified host on port 443.
     *
     * @param host Host name.
     * @return Client slice.
     */
    Slice https(String host);

    /**
     * Create client slice sending HTTPS requests to specified host.
     *
     * @param host Host name.
     * @param port Target port.
     * @return Client slice.
     */
    Slice https(String host, int port);
}
