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
import com.auto1.pantera.vertx.VertxSliceServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.reactivex.core.Vertx;
import java.util.concurrent.atomic.AtomicReference;

/**
 * HTTP server with dynamically controlled behavior for usage in tests.
 *
 * @since 0.1
 * @todo #23:30min Create and use JUnit extension for `HttpServer` management.
 *  Every test suite is required to create `HttpServer`, start it before each test,
 *  memorize instance and stop after test is finished.
 *  This logic may be extracted to JUnit extension, so it won't be duplicated in every test class.
 */
public class HttpServer {

    /**
     * Vert.x instance used for test server.
     */
    private Vertx vertx;

    /**
     * Vert.x used to serve HTTP request.
     */
    private VertxSliceServer server;

    /**
     * Listened port.
     */
    private int port;

    /**
     * Reference to handler slice used in test.
     */
    private final AtomicReference<Slice> handler = new AtomicReference<>();

    /**
     * Start the server.
     *
     * @return Listened port.
     */
    public int start() {
        return this.start(new HttpServerOptions().setPort(0));
    }

    /**
     * Start the server.
     * @param options Options to use.
     * @return Listened port.
     */
    public int start(final HttpServerOptions options) {
        // Loopback only: the client of a test connects to 127.0.0.1, never to a
        // "localhost" that resolves to another program's listener on the same port.
        options.setHost("127.0.0.1");
        this.vertx = Vertx.vertx();
        this.server = new VertxSliceServer(
            this.vertx,
            (line, headers, body) -> this.handler.get().response(line, headers, body),
            options
        );
        this.port = this.server.start();
        return this.port;
    }

    /**
     * Get port the servers listens on.
     *
     * @return Listened port.
     */
    public int port() {
        return this.port;
    }

    /**
     * Stop the server releasing all resources.
     */
    public void stop() {
        this.server.close();
        this.vertx.close();
    }

    /**
     * Update handler slice.
     *
     * @param value Handler slice.
     */
    public void update(final Slice value) {
        this.handler.set(value);
    }
}
