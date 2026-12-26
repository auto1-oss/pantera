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
package com.auto1.pantera.test.vertxmain;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * A port that another program holds, so that a server binding it fails with a
 * {@link java.net.BindException}. The socket listens on the wildcard address
 * without address reuse: a socket bound to {@code 127.0.0.1} alone does not stop
 * the wildcard bind of a Vert.x server on every operating system.
 *
 * @since 2.2.21
 */
public final class HeldPort implements AutoCloseable {

    /**
     * The held socket.
     */
    private final ServerSocket socket;

    /**
     * Takes a free port and holds it until closed.
     * @throws IOException When no port can be taken
     */
    public HeldPort() throws IOException {
        this.socket = new ServerSocket();
        this.socket.setReuseAddress(false);
        this.socket.bind(new InetSocketAddress(0));
    }

    /**
     * The held port.
     * @return Port
     */
    public int port() {
        return this.socket.getLocalPort();
    }

    @Override
    public void close() throws IOException {
        this.socket.close();
    }
}
