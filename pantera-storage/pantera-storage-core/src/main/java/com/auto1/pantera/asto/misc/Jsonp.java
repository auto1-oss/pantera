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
package com.auto1.pantera.asto.misc;

import javax.json.spi.JsonProvider;

/**
 * The JSON-P provider, looked up once.
 *
 * <p>Each {@code javax.json.Json.createReader}, {@code createObjectBuilder},
 * {@code createArrayBuilder} ... call looks the provider up again: a
 * service-loader scan of every jar on the class path. On the server's class
 * path (some 260 jars) that is about 14 microseconds a call, two hundred
 * times the cost of the builder it returns, and code that builds a document
 * value by value pays it for every value. Code on a request path creates its
 * readers and builders from the provider held here instead.</p>
 *
 * <p>The provider is the one {@code Json} would return, and it is
 * thread-safe: it holds no per-document state.</p>
 *
 * @since 2.2.21
 */
public final class Jsonp {

    /**
     * The provider.
     */
    public static final JsonProvider PROVIDER = JsonProvider.provider();

    /**
     * Not instantiated.
     */
    private Jsonp() {
    }
}
