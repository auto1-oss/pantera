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
package com.auto1.pantera.http.log;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import java.util.List;

/**
 * Client address of a repository request that a client cannot choose.
 *
 * <p>A listener that ignores forwarding headers (the proxy protocol, or HTTP/3)
 * takes the address the load balancer
 * reports as the peer and ignores forwarding headers. Otherwise forwarding
 * headers count only while {@code trust_forwarded_headers} is on (read at call
 * time): the right-most {@code X-Forwarded-For} entry, the one the nearest
 * trusted proxy appended, then {@code X-Real-IP}, then the peer.</p>
 *
 * @since 2.2.21
 */
public final class ClientAddress {

    private ClientAddress() {
    }

    /**
     * Resolve the client address.
     * @param headers Request headers
     * @param peer Address of the connection peer, may be null
     * @param ignoreForwarded Whether forwarding headers are ignored (proxy-protocol
     *  or peer-only listener)
     * @return Address, or null when nothing is known
     */
    public static String of(
        final Headers headers, final String peer, final boolean ignoreForwarded
    ) {
        String found = null;
        if (!ignoreForwarded && ClientBaseUrlSettingsRegistry.active().trustForwardedHeaders()) {
            found = ClientAddress.rightMost(headers.values("x-forwarded-for"));
            if (found == null) {
                found = ClientAddress.rightMost(headers.values("x-real-ip"));
            }
        }
        if (found == null && peer != null) {
            final String trimmed = peer.trim();
            if (!trimmed.isEmpty() && !"unknown".equals(trimmed)) {
                found = trimmed;
            }
        }
        return found;
    }

    /**
     * Right-most non-empty entry over the values of a header, entries split
     * by comma.
     * @param values Header values
     * @return Entry or null
     */
    private static String rightMost(final List<String> values) {
        String res = null;
        for (final String value : values) {
            for (final String part : value.split(",")) {
                final String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    res = trimmed;
                }
            }
        }
        return res;
    }
}
