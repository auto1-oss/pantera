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

import java.util.List;
import java.util.Optional;

/**
 * The {@link ScopedKeyring} of the process: Terraform providers and Maven
 * signature checks (scope {@link ScopedKeyring#MAVEN}) read their trusted keys
 * from it. {@code VertxMain} installs the database keyring
 * when a database is configured and an {@link InMemoryScopedKeyring}
 * otherwise. Before that, the keyring fails closed: it trusts no key, expects
 * a signature in every scope, and refuses to store anything.
 *
 * @since 2.2.21
 */
public final class ScopedKeyrings {

    /**
     * Keyring of a process that installed none.
     */
    private static final ScopedKeyring NONE = new NotInstalled();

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
     * @return The installed keyring, or one that fails closed when none is
     *  installed
     */
    public static ScopedKeyring active() {
        final ScopedKeyring current = ScopedKeyrings.installed;
        final ScopedKeyring res;
        if (current == null) {
            res = ScopedKeyrings.NONE;
        } else {
            res = current;
        }
        return res;
    }

    /**
     * The keyring before one is installed: nothing is trusted, nothing is
     * stored.
     *
     * @since 2.2.21
     */
    private static final class NotInstalled implements ScopedKeyring {

        @Override
        public KeyringStore trusted(final String scope) {
            return keyId -> Optional.empty();
        }

        @Override
        public List<ScopedKey> trustedKeys(final String scope) {
            return List.of();
        }

        @Override
        public Trust trust(final String scope, final long keyId) {
            return Trust.UNKNOWN;
        }

        @Override
        public Trust offer(final String scope, final byte[] armored, final String requestedFor) {
            throw NotInstalled.refused();
        }

        @Override
        public Mark mark(final String scope) {
            return Mark.NONE;
        }

        @Override
        public void unsignedWaiting(final String scope, final String requestedFor) {
            throw NotInstalled.refused();
        }

        @Override
        public List<ScopedKey> all() {
            return List.of();
        }

        @Override
        public List<ScopeMark> marks() {
            return List.of();
        }

        @Override
        public void add(
            final String scope, final byte[] armored, final String description, final String actor
        ) {
            throw NotInstalled.refused();
        }

        @Override
        public boolean approve(final String scope, final String keyIdHex, final String actor) {
            throw NotInstalled.refused();
        }

        @Override
        public Dropped drop(
            final String scope, final String keyIdHex, final boolean keepTrusted,
            final String actor
        ) {
            throw NotInstalled.refused();
        }

        @Override
        public void setMark(final String scope, final Mark mark, final String actor) {
            throw NotInstalled.refused();
        }

        @Override
        public void invalidate() {
            // Nothing is cached.
        }

        /**
         * The failure of a change.
         *
         * @return Exception
         */
        private static IllegalStateException refused() {
            return new IllegalStateException("No PGP keyring is installed");
        }
    }
}
