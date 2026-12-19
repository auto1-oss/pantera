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
package com.auto1.pantera.vertx;

import io.vertx.core.http.HttpServerOptions;
import java.lang.reflect.Field;

/**
 * Makes a test server listen on the loopback address only.
 *
 * <p>A server bound to the wildcard address with address reuse (what Vert.x does) can
 * be given a port that another program listens on at {@code 127.0.0.1}. Requests of
 * the test to {@code 127.0.0.1} then reach that program, which answers late, wrongly or
 * not at all. Bound to {@code 127.0.0.1} itself, the server never gets such a port.
 * The server keeps the options of its production constructor; only the host changes.
 *
 * @since 2.2.21
 */
final class LoopbackServer {

    private LoopbackServer() {
    }

    /**
     * Sets the loopback host in the options of the server.
     * @param server Server, not started yet
     * @return The same server
     */
    static VertxSliceServer of(final VertxSliceServer server) {
        try {
            final Field field = VertxSliceServer.class.getDeclaredField("options");
            field.setAccessible(true);
            ((HttpServerOptions) field.get(server)).setHost("127.0.0.1");
            return server;
        } catch (final ReflectiveOperationException err) {
            throw new IllegalStateException(err);
        }
    }
}
