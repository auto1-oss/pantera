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
package com.auto1.pantera.security.pgp;

/**
 * The {@link ScopedKeyring} of the process, as {@link KeyringStoreRegistry}
 * is for the Maven keyring. {@code VertxMain} installs the database keyring
 * when a database is configured and an in-memory one otherwise.
 *
 * @since 2.2.21
 */
public final class ScopedKeyrings {

    /**
     * Keyring of a process that installed none: in memory, as without a
     * database.
     */
    private static final ScopedKeyring FALLBACK = new InMemoryScopedKeyring();

    /**
     * The installed keyring, or null before boot wiring runs.
     */
    private static volatile ScopedKeyring installed;

    /**
     * Ctor.
     */
    private ScopedKeyrings() {
    }

    /**
     * Install the keyring of the process. A later call replaces it.
     *
     * @param keyring Keyring
     */
    public static void install(final ScopedKeyring keyring) {
        ScopedKeyrings.installed = keyring;
    }

    /**
     * Remove the installed keyring (tests, shutdown).
     */
    public static void uninstall() {
        ScopedKeyrings.installed = null;
    }

    /**
     * The keyring of the process.
     *
     * @return The installed keyring, or an in-memory one when none is
     *  installed
     */
    public static ScopedKeyring active() {
        final ScopedKeyring current = ScopedKeyrings.installed;
        final ScopedKeyring res;
        if (current == null) {
            res = ScopedKeyrings.FALLBACK;
        } else {
            res = current;
        }
        return res;
    }
}
