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
package com.auto1.pantera.composer.http.proxy;

import java.io.IOException;
import java.net.URL;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Counts the JSON-P provider look-ups a piece of code makes.
 *
 * <p>Every {@code javax.json.Json.createReader/createObjectBuilder/...}
 * looks the provider up again: a service-loader scan of every jar on the
 * class path. On the server's class path one look-up costs about as much
 * as parsing a small document, so code on a request path must not make one
 * per value it builds. The scan asks the thread's context class loader for
 * the provider's service file; this loader counts those requests.</p>
 *
 * @since 2.2.21
 */
final class JsonProviderLookups extends ClassLoader {

    /**
     * The service file a provider look-up reads.
     */
    private static final String SERVICE = "META-INF/services/javax.json.spi.JsonProvider";

    /**
     * Look-ups seen.
     */
    private final AtomicInteger seen;

    /**
     * Ctor.
     * @param parent Loader that answers every request
     */
    private JsonProviderLookups(final ClassLoader parent) {
        super(parent);
        this.seen = new AtomicInteger();
    }

    /**
     * Run a piece of code and count the provider look-ups it makes.
     * @param code Code to run on this thread
     * @param <T> Result type
     * @return Number of look-ups
     */
    static <T> int during(final Supplier<T> code) {
        final Thread thread = Thread.currentThread();
        final ClassLoader previous = thread.getContextClassLoader();
        final JsonProviderLookups lookups = new JsonProviderLookups(previous);
        thread.setContextClassLoader(lookups);
        try {
            code.get();
        } finally {
            thread.setContextClassLoader(previous);
        }
        return lookups.seen.get();
    }

    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        if (JsonProviderLookups.SERVICE.equals(name)) {
            this.seen.incrementAndGet();
        }
        return super.getResources(name);
    }
}
